package com.pkq.knowledgegraph.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import dev.langchain4j.model.chat.ChatLanguageModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class LlmExtractionService {

    private final ChatLanguageModel chatLanguageModel;
    private final ObjectMapper objectMapper;
    private final RuleBasedExtractionService ruleBasedExtractionService;

    /** 最大重试次数 */
    private static final int MAX_RETRY = 3;

    private static final String SYSTEM_PROMPT = """
            你是一个知识图谱抽取专家，专注于人工智能、大语言模型、RAG、向量检索、Embedding 等技术领域。

            请从用户给出的笔记文本中抽取知识实体和实体间的关系，只输出 JSON，不要输出任何解释性文字。

            输出格式必须严格如下：
            {
              "nodes": [
                {"name": "RAG", "type": "Concept", "description": "检索增强生成，结合检索与生成的技术范式"}
              ],
              "edges": [
                {"source": "RAG", "target": "向量检索", "relation": "DEPENDS_ON"}
              ]
            }

            约束条件：
            1. type 只能是 Concept、Person、Event 之一，绝大多数情况用 Concept。
               （不要输出 Document —— 笔记本身由系统维护，不是知识点。）
            2. relation 只能是 DEPENDS_ON、RELATED_TO、IS_A、USED_IN、CREATED_BY 之一。
               - DEPENDS_ON：依赖关系，A 依赖 B
               - RELATED_TO：相关关系，A 与 B 有关联
               - IS_A：上下位关系，A 是 B 的一种
               - USED_IN：A 被应用在 B 中
               - CREATED_BY：A 由 B 提出/创建
            3. 实体名要简洁规范，2 到 10 个字，不要带解释性后缀。
            4. 只抽取文本中明确提到的内容，严禁脑补文本中不存在的知识。
            5. 抽取 5 到 15 个实体、5 到 20 条关系。
            6. edges 中的 source 和 target 必须出现在 nodes 的 name 中，不能凭空出现。
            7. 如果文本与 AI、大模型、RAG、向量检索等技术无关，仍然按上述规则抽取，不要拒绝回答。
            """;

    /**
     * 调用大模型抽取实体和关系。
     * 失败会自动重试，最多 3 次；仍失败则降级到规则抽取（P0-2 兜底），
     * 保证笔记不因大模型故障而解析失败。
     */
    public ExtractionResult extract(String noteContent) {
        String userMessage = SYSTEM_PROMPT + "\n\n以下是需要解析的笔记内容：\n" + noteContent;

        for (int attempt = 1; attempt <= MAX_RETRY; attempt++) {
            try {
                String raw = chatLanguageModel.generate(userMessage);
                log.info("第 {} 次抽取，模型原始返回长度: {}", attempt, raw.length());

                ExtractionResult result = objectMapper.readValue(cleanJson(raw), ExtractionResult.class);

                // 过滤掉引用了不存在实体的关系，防止写入时报错
                result.setEdges(filterValidEdges(result));

                log.info("抽取成功: {} 个实体, {} 条关系",
                        result.getNodes().size(), result.getEdges().size());
                return result;

            } catch (Exception e) {
                log.warn("第 {} 次抽取失败: {}", attempt, e.getMessage());
            }
        }

        // 3 次重试全部失败 → 降级到规则抽取，而不是直接抛 500
        log.warn("LLM 抽取 {} 次重试全部失败，降级到规则抽取兜底", MAX_RETRY);
        ExtractionResult fallback = ruleBasedExtractionService.extract(noteContent);
        if (!fallback.getNodes().isEmpty()) {
            log.info("规则抽取兜底成功: {} 个实体, {} 条关系",
                    fallback.getNodes().size(), fallback.getEdges().size());
            return fallback;
        }

        // 规则抽取也拿不到实体（比如笔记是空文本/纯代码），只能抛业务异常
        throw new BusinessException(500, "AI 解析失败，已重试 3 次，且规则抽取未发现可用实体，请检查笔记内容");
    }

    /**
     * 大模型经常把 JSON 包在 ```json ... ``` 代码块里，
     * 也可能前后带几句废话。这里统一清洗成纯 JSON。
     */
    private String cleanJson(String raw) {
        String json = raw.trim();

        // 去掉 markdown 代码围栏
        if (json.startsWith("```")) {
            json = json.replaceAll("^```[a-zA-Z]*\\s*", "");
            json = json.replaceAll("```\\s*$", "");
            json = json.trim();
        }

        // 截取第一个 { 到最后一个 } 之间的内容
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("返回内容中找不到 JSON");
        }
        return json.substring(start, end + 1);
    }

    /**
     * 只保留 source 和 target 都在 nodes 里的关系。
     * 大模型偶尔会造出孤立的边，直接写进 Neo4j 会产生悬空引用。
     */
    private List<GraphEdge> filterValidEdges(ExtractionResult result) {
        Set<String> nodeNames = new HashSet<>();
        if (result.getNodes() != null) {
            for (GraphNode node : result.getNodes()) {
                if (node.getName() != null && !node.getName().isBlank()) {
                    nodeNames.add(node.getName());
                }
            }
        }

        List<GraphEdge> valid = new ArrayList<>();
        if (result.getEdges() == null) {
            return valid;
        }

        for (GraphEdge edge : result.getEdges()) {
            if (edge.getSource() != null && edge.getTarget() != null
                    && nodeNames.contains(edge.getSource())
                    && nodeNames.contains(edge.getTarget())) {
                valid.add(edge);
            } else {
                log.warn("丢弃无效关系: {} -[{}]-> {}", edge.getSource(), edge.getRelation(), edge.getTarget());
            }
        }
        return valid;
    }
}