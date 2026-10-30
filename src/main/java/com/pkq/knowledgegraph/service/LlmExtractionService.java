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
    private final ExtractionPromptService extractionPromptService;

    /** 最大重试次数 */
    private static final int MAX_RETRY = 3;

    /**
     * 调用大模型抽取实体和关系。
     * 失败会自动重试，最多 3 次；仍失败则降级到规则抽取（P0-2 兜底），
     * 保证笔记不因大模型故障而解析失败。
     *
     * 需要 userId 是因为 Prompt 可以按用户自定义：同一篇笔记，
     * 不同用户配置的抽取规则不同，结果也应该不同。
     */
    public ExtractionResult extract(Long userId, String noteContent) {
        String systemPrompt = extractionPromptService.currentPrompt(userId);
        String userMessage = systemPrompt + "\n\n以下是需要解析的笔记内容：\n" + noteContent;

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