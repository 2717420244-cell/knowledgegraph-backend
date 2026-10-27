package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于规则的实体抽取兜底（P0-2：文档与代码一致性）。
 *
 * 使用场景：LlmExtractionService 3 次重试全部失败时降级调用，
 * 保证笔记不因大模型故障而解析失败（readme 承诺的"抽取失败回退到规则抽取"）。
 *
 * 抽取策略（领域无关，纯规则）：
 *   1. 中文：对每个连续汉字段做 2~6 元 n-gram 词频统计（中文无分词，
 *      整段贪婪正则会把"依赖向量检索"当一个词、吞掉"向量检索"）。
 *      评分 = 出现次数 × 词长，让多次出现的长词胜出；
 *      再做包含抑制——已选词的子串/超串不再入选，避免"向量检索"与"检索"重复建点
 *   2. 英文：首字母大写词（Embedding / Transformer）、含大写混合词（HNSW 索引、
 *      Prompt2Prompt）、全大写缩写（RAG / GPT-4 / BERT），过滤英文停用词
 *   3. 加粗 Markdown 实体：**xxx** 中的词加权收录（作者强调的概念）
 * 关系策略：同句共现 → RELATED_TO（保守，不脑补方向与类型）
 */
@Slf4j
@Service
public class RuleBasedExtractionService {

    /** 连续汉字段（n-gram 的原料，单字不成词直接跳过） */
    private static final Pattern CHINESE_RUN = Pattern.compile("[\\u4e00-\\u9fa5]{2,}");

    /** n-gram 长度范围：2 ~ 6 元 */
    private static final int MIN_GRAM = 2;
    private static final int MAX_GRAM = 6;

    /**
     * 英文术语（按优先级）：
     * 首字母大写词（Embedding/Transformer/Query）
     * | 含大写字母的混合词（iPhone/Prompt2Prompt）
     * | 全大写缩写（RAG/BERT/HNSW/GPT-4）
     */
    private static final Pattern ENGLISH_TERM = Pattern.compile(
            "[A-Z][a-z]{2,}"
                    + "|[A-Za-z][a-zA-Z0-9]*[A-Z][a-zA-Z0-9]*"
                    + "|[A-Z]{2,}[0-9]*(?:-[0-9]+)?");

    /** Markdown 加粗片段 */
    private static final Pattern BOLD_TEXT = Pattern.compile("\\*\\*(.+?)\\*\\*");

    /** 出现次数达到该值才收录为实体（抗噪；加粗词不受此限制） */
    private static final int MIN_TERM_COUNT = 2;

    /** 最多抽取的实体数，与 LLM Prompt 的 5~15 对齐 */
    private static final int MAX_NODES = 15;

    /** 无意义的常见中文词，n-gram 命中直接丢弃 */
    private static final Set<String> STOP_WORDS = Set.of(
            "这个", "那个", "什么", "如何", "可以", "我们", "他们", "自己", "问题", "方法", "方式",
            "内容", "文本", "用户", "系统", "技术", "模型", "数据", "信息", "结构", "过程", "特点",
            "时候", "地方", "东西", "一下", "一些", "很多", "非常", "直接", "间接", "同时", "然后",
            "例如", "比如", "因此", "所以", "但是", "如果", "这样", "那样", "之后", "之前", "目前",
            "依赖", "机制", "架构", "组件", "效果", "质量", "概念", "介绍", "说明", "常见", "解决"
    );

    /** 句首大写的常见英文虚词，不是术语 */
    private static final Set<String> ENGLISH_STOP_WORDS = Set.of(
            "The", "And", "But", "For", "Not", "With", "This", "That", "Then", "When", "What",
            "How", "Why", "Are", "Was", "Were", "Has", "Have", "Had", "Its", "Their", "There",
            "These", "Those", "You", "They", "She", "His", "Her", "Our", "Your", "All", "Any",
            "Can", "Will", "One", "Two", "Also", "Into", "From", "Over", "Under", "Some",
            "More", "Most", "Only", "Very", "Such", "Than", "Too", "Just", "Because", "While",
            "Which", "Where", "Who"
    );

    /** 单句最大长度：超过则不视为共现（粗略按逗号/句号切句） */
    private static final int MAX_SENTENCE_LEN = 80;

    /**
     * 规则抽取入口。
     * 返回结果一定满足 Neo4jGraphService.saveGraph 的约束：
     * edges 的 source/target 都在 nodes 中。
     */
    public ExtractionResult extract(String noteContent) {
        ExtractionResult result = new ExtractionResult();
        if (noteContent == null || noteContent.isBlank()) {
            return result;
        }

        String content = stripMarkdownNoise(noteContent);

        // 1. 统计候选词频（LinkedHashMap 保持首次出现顺序，排序打平时结果稳定）
        Map<String, Integer> termCount = new LinkedHashMap<>();
        countChineseNgrams(content, termCount);
        countEnglishTerms(content, termCount);

        // 2. 加粗词加权（作者强调的概念，最可能是实体）
        Map<String, Integer> boldBonus = new HashMap<>();
        applyBoldBonus(content, termCount, boldBonus);

        // 3. 评分排序 + 包含抑制，截取 TOP N 作为实体
        List<String> topTerms = selectTopTerms(termCount, boldBonus);

        if (topTerms.isEmpty()) {
            log.warn("规则抽取：未发现候选实体，返回空结果");
            return result;
        }

        for (String term : topTerms) {
            GraphNode node = new GraphNode();
            node.setName(term);
            node.setType("Concept");
            node.setDescription("规则抽取降级生成：原文中出现 " + termCount.get(term) + " 次");
            result.getNodes().add(node);
        }

        // 4. 同句共现建 RELATED_TO 边
        buildCooccurrenceEdges(content, topTerms, result);

        log.info("规则抽取完成: {} 个实体, {} 条关系（降级路径）",
                result.getNodes().size(), result.getEdges().size());
        return result;
    }

    /** 去掉 Markdown 标记，保留正文文字（加粗符号留着给 bold 抽取用） */
    private String stripMarkdownNoise(String content) {
        // 去代码块（代码不是知识实体来源）
        String s = content.replaceAll("(?s)```.*?```", " ");
        // 去链接目标，保留链接文字：[text](url) → text
        s = s.replaceAll("\\[([^]]+)]\\([^)]+\\)", "$1");
        // 去标题井号与列表符号
        s = s.replaceAll("(?m)^#{1,6}\\s*", "").replaceAll("(?m)^[-*+]\\s+", "");
        return s;
    }

    /**
     * 中文 n-gram 词频统计：对每个连续汉字段枚举 2~6 元子串并计数。
     * 例如"依赖向量检索"会产出"向量检索"这个 4-gram，从而不被整段匹配吞掉。
     */
    private void countChineseNgrams(String content, Map<String, Integer> termCount) {
        Matcher m = CHINESE_RUN.matcher(content);
        while (m.find()) {
            String run = m.group();
            int len = run.length();
            for (int n = MIN_GRAM; n <= Math.min(MAX_GRAM, len); n++) {
                for (int start = 0; start + n <= len; start++) {
                    String gram = run.substring(start, start + n);
                    if (STOP_WORDS.contains(gram)) {
                        continue;
                    }
                    termCount.merge(gram, 1, Integer::sum);
                }
            }
        }
    }

    private void countEnglishTerms(String content, Map<String, Integer> termCount) {
        Matcher en = ENGLISH_TERM.matcher(content);
        while (en.find()) {
            String term = en.group();
            if (!ENGLISH_STOP_WORDS.contains(term)) {
                termCount.merge(term, 1, Integer::sum);
            }
        }
    }

    /**
     * 加粗词加权：**xxx** 中的词 +10；
     * 若加粗的是一个长短语（如"**检索增强生成技术**"），给其中包含的候选词 +3。
     */
    private void applyBoldBonus(String content, Map<String, Integer> termCount,
                                Map<String, Integer> boldBonus) {
        Matcher m = BOLD_TEXT.matcher(content);
        while (m.find()) {
            String inner = m.group(1).trim();
            if (inner.isEmpty() || inner.length() > 12) {
                continue;
            }
            if (termCount.containsKey(inner)) {
                boldBonus.merge(inner, 10, Integer::sum);
            } else {
                for (String cand : termCount.keySet()) {
                    if (cand.length() >= 3 && inner.contains(cand)) {
                        boldBonus.merge(cand, 3, Integer::sum);
                    }
                }
            }
        }
    }

    /**
     * 评分 = (出现次数 + 加粗权重) × 词长，取分数最高且互不包含的前 MAX_NODES 个词。
     * 包含抑制：候选与任一已选词互为子串/超串时跳过，
     * 避免"向量检索"入选后"检索""向量"再重复建点。
     */
    private List<String> selectTopTerms(Map<String, Integer> termCount,
                                        Map<String, Integer> boldBonus) {
        List<Map.Entry<String, Integer>> candidates = new ArrayList<>();
        for (Map.Entry<String, Integer> e : termCount.entrySet()) {
            if (e.getValue() >= MIN_TERM_COUNT || boldBonus.containsKey(e.getKey())) {
                candidates.add(e);
            }
        }

        candidates.sort((a, b) -> {
            int sa = score(a, boldBonus);
            int sb = score(b, boldBonus);
            if (sa != sb) {
                return Integer.compare(sb, sa);
            }
            // 打平：长词优先（更可能是完整术语），再按字典序保证稳定
            int la = a.getKey().length();
            int lb = b.getKey().length();
            if (la != lb) {
                return Integer.compare(lb, la);
            }
            return a.getKey().compareTo(b.getKey());
        });

        List<String> picked = new ArrayList<>();
        for (Map.Entry<String, Integer> c : candidates) {
            String term = c.getKey();
            boolean contained = false;
            for (String p : picked) {
                if (p.contains(term) || term.contains(p)) {
                    contained = true;
                    break;
                }
            }
            if (!contained) {
                picked.add(term);
                if (picked.size() >= MAX_NODES) {
                    break;
                }
            }
        }
        return picked;
    }

    private int score(Map.Entry<String, Integer> e, Map<String, Integer> boldBonus) {
        int count = e.getValue() + boldBonus.getOrDefault(e.getKey(), 0);
        return count * e.getKey().length();
    }

    /** 同句共现的实体之间建 RELATED_TO 边，按句子顺序 source → target */
    private void buildCooccurrenceEdges(String content, List<String> terms, ExtractionResult result) {
        String[] sentences = content.split("[。！？；，,;!?\\n]");
        List<GraphEdge> edges = result.getEdges();

        for (String sentence : sentences) {
            String s = sentence.trim();
            if (s.length() == 0 || s.length() > MAX_SENTENCE_LEN * 2) {
                continue;
            }
            // 找出这句话里出现的实体，按出现顺序
            List<String> present = new ArrayList<>();
            for (String term : terms) {
                if (s.contains(term)) {
                    present.add(term);
                }
            }
            // 相邻共现建边（链式，避免一句 N 个实体产生 N² 条边）
            for (int i = 0; i + 1 < present.size(); i++) {
                GraphEdge edge = new GraphEdge();
                edge.setSource(present.get(i));
                edge.setTarget(present.get(i + 1));
                edge.setRelation("RELATED_TO");
                if (!containsEdge(edges, edge)) {
                    edges.add(edge);
                }
            }
        }
    }

    private boolean containsEdge(List<GraphEdge> edges, GraphEdge e) {
        for (GraphEdge edge : edges) {
            if (edge.getSource().equals(e.getSource()) && edge.getTarget().equals(e.getTarget())) {
                return true;
            }
        }
        return false;
    }
}
