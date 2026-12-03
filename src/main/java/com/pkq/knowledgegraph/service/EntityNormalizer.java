package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 实体归一化：在写库之前把同一实体的不同写法合并成一个节点。
 *
 * 不引向量、不调模型，全靠规则，因此可解释、可单测：
 * 1. 清洗：去掉 Markdown 强调符、全角转半角、折叠空格
 * 2. 归组：小写 + 去掉所有标点与空格 → 查别名词典 → 各别名指向同一个规范名
 * 3. 兜底：去掉末尾的「技术 / 方法 / 方案 / 概念」再查一次词典（"RAG 技术" → "RAG"）
 * 4. 合并：同组节点留一个，描述取最长的那条，关系端点改写成规范名
 *
 * 刻意不做「编辑距离 / 相似度阈值」合并：阈值合并最容易把 "Transformer" 和 "自注意力"
 * 这类相关但不同的概念并掉，图谱里丢掉的区分度是找不回来的；词表覆盖不到时宁可留着两个节点。
 */
@Slf4j
@Component
public class EntityNormalizer {

    /** 少于两个字符的名字不参与合并，避免 "AI" 之类被并进别的词 */
    private static final int MIN_MERGE_LENGTH = 2;

    /** 尾巴上的通用词，去掉它再查一次词典 */
    private static final List<String> TRAILING_NOISE = List.of("技术", "方法", "方案", "概念", "理论");

    /**
     * 别名词典：key 是「小写 + 去掉标点空格」后的写法，value 是规范名。
     *
     * 只收本项目笔记里真实出现过的同义词，不做通用词表——收得越宽，误合并的风险越大。
     */
    private static final Map<String, String> ALIASES = buildAliases();

    /**
     * 反向索引：规范名 → 该组全部写法（比较键形式）。
     * F-11 查询侧展开用：给定任意一个别名，能拿到同组的其他写法。
     */
    private static final Map<String, Set<String>> ALIAS_GROUPS = buildAliasGroups();

    private static Map<String, Set<String>> buildAliasGroups() {
        Map<String, Set<String>> groups = new HashMap<>();
        for (Map.Entry<String, String> entry : ALIASES.entrySet()) {
            groups.computeIfAbsent(entry.getValue(), k -> new LinkedHashSet<>()).add(entry.getKey());
        }
        return groups;
    }

    /**
     * F-11：把一个写法展开成同组的全部写法（比较键形式：小写、去标点空格）。
     *
     * <p>入图时词典已经把「LLM」归一成「大语言模型」，但用户问题里出现的还是别名，
     * 检索侧等值匹配就召不回。查询前用这个方法把别名展开成候选集，再与图里
     * 实际存在的节点名求交集——词典只负责「哪些写法算同一个东西」，
     * 图里有没有这个节点以数据库为准，不拿词典当事实。
     *
     * <p>未命中词典时返回空集，调用方自行决定是否保留原写法。
     */
    public static Set<String> expandAliases(String name) {
        if (name == null || name.isBlank()) {
            return Set.of();
        }
        String raw = comparisonKey(name);
        if (raw.isEmpty()) {
            return Set.of();
        }
        String canonical = ALIASES.get(raw);
        if (canonical == null) {
            String trimmed = stripTrailingNoise(raw);
            if (!trimmed.equals(raw)) {
                canonical = ALIASES.get(trimmed);
            }
        }
        if (canonical == null) {
            return Set.of();
        }
        Set<String> forms = ALIAS_GROUPS.get(canonical);
        return forms == null ? Set.of() : new LinkedHashSet<>(forms);
    }

    /**
     * 比较键：清洗后小写、只留字母数字汉字。词典查找与查询侧匹配共用同一把尺子。
     */
    public static String comparisonKey(String name) {
        return rawKey(clean(name));
    }

    /**
     * 归一化入口：返回新的结果对象，不改入参（调用方可能还要拿原始数量做对比日志）。
     */
    public ExtractionResult normalize(ExtractionResult result) {
        if (result == null || result.getNodes() == null || result.getNodes().isEmpty()) {
            return result;
        }

        // 第一次遍历：按归组键聚合并选出规范名
        Map<String, Group> groups = new LinkedHashMap<>();
        for (GraphNode node : result.getNodes()) {
            if (node == null) {
                continue;
            }
            String cleaned = clean(node.getName());
            if (cleaned.length() < MIN_MERGE_LENGTH) {
                continue;
            }
            String key = groupKey(cleaned);
            Group group = groups.computeIfAbsent(key, k -> new Group());
            group.add(cleaned, node);
        }

        // 第二次遍历：生成合并后的节点
        List<GraphNode> mergedNodes = new ArrayList<>();
        Map<String, String> groupToCanonical = new HashMap<>();
        for (Map.Entry<String, Group> entry : groups.entrySet()) {
            Group group = entry.getValue();
            String canonical = group.pickCanonical();
            if (canonical == null) {
                continue;
            }
            GraphNode merged = new GraphNode();
            merged.setName(canonical);
            merged.setType(group.pickType());
            merged.setDescription(group.pickDescription());
            mergedNodes.add(merged);
            groupToCanonical.put(entry.getKey(), canonical);
        }

        // 第三次遍历：关系端点改写成规范名，去自环、去重复边
        List<GraphEdge> mergedEdges = new ArrayList<>();
        Set<String> edgeKeys = new LinkedHashSet<>();
        for (GraphEdge edge : result.getEdges()) {
            if (edge == null) {
                continue;
            }
            String source = groupToCanonical.get(groupKey(edge.getSource()));
            String target = groupToCanonical.get(groupKey(edge.getTarget()));
            // 端点不在节点表里（被过滤/被丢弃）的边直接扔掉，避免写出悬空边
            if (source == null || target == null) {
                continue;
            }
            // 合并后 A->A 是自环，没有信息量
            if (source.equals(target)) {
                continue;
            }
            String relation = edge.getRelation() == null ? "" : edge.getRelation().trim();
            String edgeKey = source + "|" + relation + "|" + target;
            if (!edgeKeys.add(edgeKey)) {
                continue;
            }
            GraphEdge merged = new GraphEdge();
            merged.setSource(source);
            merged.setTarget(target);
            merged.setRelation(relation);
            mergedEdges.add(merged);
        }

        if (mergedNodes.size() < result.getNodes().size() || mergedEdges.size() < result.getEdges().size()) {
            log.info("实体归一化：节点 {} → {}，关系 {} → {}",
                    result.getNodes().size(), mergedNodes.size(),
                    result.getEdges() == null ? 0 : result.getEdges().size(), mergedEdges.size());
        }

        ExtractionResult normalized = new ExtractionResult();
        normalized.setNodes(mergedNodes);
        normalized.setEdges(mergedEdges);
        return normalized;
    }

    /**
     * 归组键：直接可复用做单测。
     * 返回值形如 "c:rag"（词典命中，归到 RAG）或 "k:transformer"（未命中，按原写法）。
     */
    public String groupKey(String rawName) {
        String cleaned = clean(rawName);
        String raw = rawKey(cleaned);
        if (raw.isEmpty()) {
            return "";
        }

        String canonical = canonicalForm(cleaned);
        return canonical == null ? "k:" + stripTrailingNoise(raw) : "c:" + rawKey(canonical);
    }

    /**
     * 规范化写法：去掉 Markdown 强调符与首尾空白、全角转半角、折叠内部空白。
     * 静态：查询侧（F-11 别名展开）与入图侧共用，不依赖实例状态。
     */
    public static String clean(String name) {
        if (name == null) {
            return "";
        }
        String s = Normalizer.normalize(name, Normalizer.Form.NFKC);
        s = s.replaceAll("[`*_~\"'“”‘’《》]", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /**
     * 比较用的键：小写，只留字母、数字、汉字。
     */
    private static String rawKey(String cleanedName) {
        return cleanedName.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /**
     * 查词典拿规范名；未命中时去掉尾巴上的通用词再查一次。
     */
    private static String canonicalForm(String cleanedName) {
        String raw = rawKey(cleanedName);
        String canonical = ALIASES.get(raw);
        if (canonical != null) {
            return canonical;
        }
        String trimmed = stripTrailingNoise(raw);
        return trimmed.equals(raw) ? null : ALIASES.get(trimmed);
    }

    private static String stripTrailingNoise(String key) {
        for (String noise : TRAILING_NOISE) {
            if (key.length() > noise.length() + 1 && key.endsWith(noise)) {
                return key.substring(0, key.length() - noise.length());
            }
        }
        return key;
    }

    private static Map<String, String> buildAliases() {
        Map<String, String> map = new HashMap<>();
        // 大语言模型（刻意不收「语言模型」：它是上位概念，并进来会把区分度弄丢）
        alias(map, "大语言模型", "大语言模型", "大模型", "大型语言模型", "llm",
                "large language model", "large language models");
        // RAG
        alias(map, "RAG", "rag", "检索增强生成", "检索增强", "retrieval augmented generation",
                "retrieval-augmented generation");
        // Embedding
        alias(map, "Embedding", "embedding", "embeddings", "嵌入", "文本嵌入", "向量嵌入");
        // 微调
        alias(map, "微调", "微调", "fine-tuning", "fine tuning", "finetuning");
        // 知识图谱（F-11：规范名自己也必须占一个键——漏掉它时「知识图谱」落在 k: 组、
        // 「KG」落在 c: 组，入图侧两者从不合并；向量数据库/向量检索同病，一并补上）
        alias(map, "知识图谱", "知识图谱", "kg", "knowledge graph", "knowledge graphs");
        // 向量数据库
        alias(map, "向量数据库", "向量数据库", "vector database", "vector db");
        // 向量检索
        alias(map, "向量检索", "向量检索", "向量搜索", "语义检索", "vector search", "semantic search");
        // 幻觉
        alias(map, "幻觉", "hallucination", "hallucinations");
        // 提示词
        alias(map, "提示词", "prompt", "prompts");
        return map;
    }

    private static void alias(Map<String, String> map, String canonical, String... forms) {
        for (String form : forms) {
            // 规范名自己也占一个键，保证 "RAG" 与 "检索增强生成" 归到同一组
            map.put(form.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", ""), canonical);
        }
    }

    /**
     * 一组同义节点。
     */
    private static class Group {

        /** 出现过的写法 → 次数 */
        private final Map<String, Integer> counts = new LinkedHashMap<>();

        private final List<GraphNode> members = new ArrayList<>();

        private final Set<String> names = new LinkedHashSet<>();

        void add(String cleanedName, GraphNode node) {
            counts.merge(cleanedName, 1, Integer::sum);
            members.add(node);
            names.add(cleanedName);
        }

        /**
         * 规范名：词典命中时用词典里的写法；否则出现次数最多的写法，次数相同取更短的那个。
         */
        String pickCanonical() {
            for (String name : names) {
                String canonical = canonicalForm(name);
                if (canonical != null) {
                    return canonical;
                }
            }
            return counts.entrySet().stream()
                    .max((a, b) -> {
                        int byCount = Integer.compare(a.getValue(), b.getValue());
                        if (byCount != 0) {
                            return byCount;
                        }
                        // 次数相同：长的写法优先（"检索增强生成" 比 "检索" 信息量大）
                        return Integer.compare(a.getKey().length(), b.getKey().length());
                    })
                    .map(Map.Entry::getKey)
                    .orElse(null);
        }

        String pickType() {
            for (GraphNode node : members) {
                if (node.getType() != null && !node.getType().isBlank()) {
                    return node.getType();
                }
            }
            return "Concept";
        }

        String pickDescription() {
            return members.stream()
                    .map(GraphNode::getDescription)
                    .filter(d -> d != null && !d.isBlank())
                    .max((a, b) -> Integer.compare(a.length(), b.length()))
                    .orElse(null);
        }
    }
}
