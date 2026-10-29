package com.pkq.knowledgegraph.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatLanguageModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;
import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import com.pkq.knowledgegraph.model.vo.RelationPath;
import com.pkq.knowledgegraph.model.vo.SourceRef;
import com.pkq.knowledgegraph.model.vo.ChatResponse;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class GraphRagService {

    private final ChatLanguageModel chatLanguageModel;
    private final Neo4jClient neo4jClient;
    private final ObjectMapper objectMapper;
    private final NoteMapper noteMapper;

    /** 最多取多少条关系路径进 Prompt */
    private static final int MAX_PATHS = 30;
    /** 每个实体最多收集多少条路径 */
    private static final int PATHS_PER_ENTITY = 20;
    /** 每篇笔记最多取几段原文进 Prompt */
    private static final int MAX_SNIPPETS_PER_NOTE = 2;
    /** Prompt 里原文片段的总字数上限，防止撑爆上下文 */
    private static final int MAX_SNIPPET_CHARS_IN_PROMPT = 1200;

    private static final String ENTITY_PROMPT = """
            你是知识图谱问答系统的实体识别模块。
            从用户的问题中提取出涉及的知识实体名称，只输出 JSON，不要解释。

            输出格式：
            {"entities": ["RAG", "微调"]}

            规则：
            1. 只提取问题中明确提到的或语义直接相关的实体，不要扩展
            2. 实体名尽量简洁，2 到 10 个字
            3. 最多提取 5 个
            4. 如果问题里没有明确实体，返回空数组
            """;

    /**
     * GraphRAG 主流程：
     * 问题 → 抽实体 → 图谱检索 → 查来源 → 组装上下文 → LLM 生成
     */
    public ChatResponse answer(String question) {
        ChatResponse response = new ChatResponse();

        // 1. 从问题里定位入口实体
        List<String> entities = extractEntitiesFromQuestion(question);
        response.setHitEntities(entities);
        log.info("从问题识别出实体: {}", entities);

        // 2. 图谱检索：收集关系路径
        List<RelationPath> paths = collectPaths(entities, PATHS_PER_ENTITY);
        response.setPaths(paths);

        // 3. 收集路径里涉及的所有节点名
        Set<String> nodeNames = new LinkedHashSet<>();
        for (RelationPath p : paths) {
            nodeNames.add(p.getSource());
            nodeNames.add(p.getTarget());
        }

        // 4. 查来源笔记，并把命中实体在正文里定位成原文片段（轻量句级溯源）
        response.setSources(findSources(nodeNames));
        fillSnippets(response.getSources());

        // 5. 图谱里什么都没有：直接明说，不调 LLM
        //    图谱查不到还让模型答，答案全靠通用知识，却仍然带"引用来源"框，
        //    观感上像是有溯源的 —— 这是最危险的一种幻觉。
        if (paths.isEmpty() && response.getSources().isEmpty()) {
            response.setHasEvidence(false);
            response.setAnswer("未在知识图谱中找到与问题相关的信息。"
                    + "请先解析相关笔记，或换个与已有关联概念相关的问题。");
            log.info("图谱无命中，直接拒答: question={}", question);
            return response;
        }

        // 6. 组装上下文并生成答案
        String prompt = buildPrompt(question, paths, response.getSources());
        String answer = chatLanguageModel.generate(prompt);
        response.setAnswer(answer);

        log.info("问答完成: 实体={}, 路径={}, 来源={}",
                entities.size(), paths.size(), response.getSources().size());
        return response;
    }

    private List<String> extractEntitiesFromQuestion(String question) {
        try {
            String raw = chatLanguageModel.generate(ENTITY_PROMPT + "\n\n问题：" + question);
            JsonNode node = objectMapper.readTree(cleanJson(raw));
            List<String> result = new ArrayList<>();
            for (JsonNode e : node.path("entities")) {
                String name = e.asText().trim();
                if (!name.isEmpty()) {
                    result.add(name);
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("实体识别失败，降级为整句匹配: {}", e.getMessage());
            return List.of(question);
        }
    }

    private List<RelationPath> collectPaths(List<String> entities, int limit) {
        List<RelationPath> paths = new ArrayList<>();

        for (String name : entities) {
            try {
                neo4jClient.query("""
                                MATCH path = (start {name: $name})-[*1..2]-(other)
                                UNWIND relationships(path) AS r
                                RETURN DISTINCT
                                       coalesce(startNode(r).name, startNode(r).title) AS source,
                                       type(r) AS relation,
                                       coalesce(endNode(r).name, endNode(r).title) AS target
                                LIMIT $limit
                                """)
                        .bind(name).to("name")
                        .bind(limit).to("limit")
                        .fetch()
                        .all()
                        .forEach(row -> paths.add(new RelationPath(
                                String.valueOf(row.get("source")),
                                String.valueOf(row.get("relation")),
                                String.valueOf(row.get("target")))));
            } catch (Exception e) {
                log.warn("实体 [{}] 子图提取失败: {}", name, e.getMessage());
            }
        }
        return paths;
    }

    /**
     * 给每条来源补上「命中的原文片段」。
     *
     * <p>图谱只记了实体与关系，答案要能落到具体句子才算溯源；
     * 这里用实体名在正文里做字符串定位，不需要分块表与向量库。
     */
    private void fillSnippets(List<SourceRef> sources) {
        for (SourceRef ref : sources) {
            if (ref.getNoteId() == null) {
                continue;
            }
            try {
                Note note = noteMapper.selectById(ref.getNoteId());
                if (note == null || note.getContent() == null || note.getContent().isBlank()) {
                    continue;
                }
                List<SnippetLocator.Snippet> hits =
                        SnippetLocator.locate(note.getContent(), ref.getRelatedEntities(), MAX_SNIPPETS_PER_NOTE);
                if (hits.isEmpty()) {
                    continue;
                }

                // 最多两段，按命中实体数排序后的顺序拼接（前端用 blockquote 换行显示）
                List<String> texts = new ArrayList<>();
                List<String> matched = new ArrayList<>();
                for (SnippetLocator.Snippet hit : hits) {
                    texts.add(hit.text());
                    for (String entity : hit.matchedEntities()) {
                        if (!matched.contains(entity)) {
                            matched.add(entity);
                        }
                    }
                }
                ref.setSnippet(String.join("\n", texts));
                ref.setSnippetStart(hits.get(0).start());
                ref.setMatchedEntities(matched);

                int related = ref.getRelatedEntities() == null ? 0 : ref.getRelatedEntities().size();
                ref.setScore(related == 0 ? 0d
                        : Math.round(matched.size() * 100.0 / related) / 100.0);
            } catch (Exception e) {
                log.warn("笔记 [{}] 片段定位失败: {}", ref.getNoteId(), e.getMessage());
            }
        }
    }

    private List<SourceRef> findSources(Set<String> nodeNames) {
        if (nodeNames.isEmpty()) {
            return List.of();
        }

        List<SourceRef> sources = new ArrayList<>();
        neo4jClient.query("""
                        MATCH (d:Document)-[:CONTAINS]->(n)
                        WHERE n.name IN $names
                        RETURN DISTINCT d.id AS noteId, d.title AS title, collect(n.name) AS entities
                        """)
                .bind(new ArrayList<>(nodeNames)).to("names")
                .fetch()
                .all()
                .forEach(row -> {
                    SourceRef ref = new SourceRef();
                    Object id = row.get("noteId");
                    if (id != null) {
                        ref.setNoteId(Long.valueOf(String.valueOf(id)));
                    }
                    ref.setNoteTitle(String.valueOf(row.get("title")));
                    Object ents = row.get("entities");
                    if (ents instanceof Collection<?> list) {
                        ref.setRelatedEntities(list.stream().map(String::valueOf).toList());
                    }
                    sources.add(ref);
                });
        return sources;
    }

    private String buildPrompt(String question, List<RelationPath> paths, List<SourceRef> sources) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个知识图谱问答助手。请基于下面从知识图谱中检索到的信息回答用户的问题。\n\n");

        sb.append("【知识图谱中的关系】\n");
        if (paths.isEmpty()) {
            sb.append("（未检索到相关关系）\n");
        } else {
            paths.stream().limit(MAX_PATHS).forEach(p -> sb.append(p.toText()).append('\n'));
        }

        sb.append("\n【相关笔记原文】\n");
        if (sources.isEmpty()) {
            sb.append("（未找到相关笔记）\n");
        } else {
            int budget = MAX_SNIPPET_CHARS_IN_PROMPT;
            for (SourceRef s : sources) {
                sb.append("- 《").append(s.getNoteTitle()).append("》（涉及：")
                        .append(String.join("、", s.getRelatedEntities())).append("）\n");
                String snippet = s.getSnippet();
                if (snippet == null || snippet.isBlank() || budget <= 0) {
                    continue;
                }
                if (snippet.length() > budget) {
                    snippet = snippet.substring(0, budget) + "…";
                }
                sb.append("  原文：").append(snippet).append('\n');
                budget -= snippet.length();
            }
        }

        sb.append("\n【用户问题】\n").append(question).append('\n');

        sb.append("""

                【回答要求】
                1. 优先使用上面图谱中的关系和笔记信息作答
                2. 图谱信息不足时，可以结合你的知识补充，但要明确说明"以下内容来自通用知识"
                3. 回答控制在 300 字以内，条理清晰
                4. 回答结束后，另起一行列出你参考了图谱中的哪些实体，格式：【参考实体】RAG、向量检索
                """);

        return sb.toString();
    }

    /** 剥掉 ``` 围栏，截出纯 JSON */
    private String cleanJson(String raw) {
        String json = raw.trim();
        if (json.startsWith("```")) {
            json = json.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("```\\s*$", "").trim();
        }
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("返回内容中找不到 JSON");
        }
        return json.substring(start, end + 1);
    }
}