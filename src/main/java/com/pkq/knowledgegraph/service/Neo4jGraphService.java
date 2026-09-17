package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class Neo4jGraphService {

    private final Neo4jClient neo4jClient;

    /** 允许的节点标签白名单。大模型给的 type 不在里面就退回 Concept。 */
    private static final Set<String> ALLOWED_LABELS = Set.of("Concept", "Person", "Event", "Document");

    /** 允许的关系类型白名单。 */
    private static final Set<String> ALLOWED_RELATIONS =
            Set.of("DEPENDS_ON", "RELATED_TO", "IS_A", "USED_IN", "CREATED_BY");

    /**
     * 把一次抽取的结果写进 Neo4j。
     * 用 MERGE 语义：已存在的节点更新属性，不存在则创建，自动去重。
     *
     * @return 写入的关系条数
     */
    public int saveGraph(Long noteId, String noteTitle, ExtractionResult result) {
        if (result == null || result.getNodes() == null || result.getNodes().isEmpty()) {
            log.warn("抽取结果为空，跳过写入");
            return 0;
        }

        // 1. 先建这篇笔记对应的 Document 节点
        mergeDocument(noteId, noteTitle);

        // 2. 建实体节点
        List<GraphNode> nodes = result.getNodes();
        for (GraphNode node : nodes) {
            if (node.getName() == null || node.getName().isBlank()) {
                continue;
            }
            mergeEntity(node);
        }

        // 3. 建实体之间的关系
        int edgeCount = 0;
        for (GraphEdge edge : result.getEdges()) {
            if (mergeRelation(edge)) {
                edgeCount++;
            }
        }

        // 4. 把笔记和它提到的实体连起来（笔记 CONTAINS 概念）
        for (GraphNode node : nodes) {
            if (node.getName() == null || node.getName().isBlank()) {
                continue;
            }
            linkNoteToEntity(noteId, node);
        }

        log.info("图谱写入完成: noteId={}, 实体={}, 关系={}",
                noteId, nodes.size(), edgeCount);
        return edgeCount;
    }

    /** 笔记节点 */
    private void mergeDocument(Long noteId, String title) {
        neo4jClient.query("""
                        MERGE (d:Document {id: $noteId})
                        SET d.title = $title, d.type = 'markdown'
                        """)
                .bind(noteId).to("noteId")
                .bind(title).to("title")
                .run();
    }

    /** 实体节点。标签走白名单，防止大模型输出污染 Cypher。 */
    private void mergeEntity(GraphNode node) {
        String label = safeLabel(node.getType());
        String cypher = String.format("""
                MERGE (n:%s {name: $name})
                SET n.description = $description
                """, label);

        neo4jClient.query(cypher)
                .bind(node.getName()).to("name")
                .bind(node.getDescription()).to("description")
                .run();
    }

    /** 实体间关系。关系类型同样走白名单。 */
    private boolean mergeRelation(GraphEdge edge) {
        String relation = safeRelation(edge.getRelation());

        String cypher = String.format("""
                MATCH (a {name: $source}), (b {name: $target})
                MERGE (a)-[r:%s]->(b)
                """, relation);

        neo4jClient.query(cypher)
                .bind(edge.getSource()).to("source")
                .bind(edge.getTarget()).to("target")
                .run();

        return true;
    }

    /** 笔记 CONTAINS 实体 */
    private void linkNoteToEntity(Long noteId, GraphNode node) {
        String label = safeLabel(node.getType());
        String cypher = String.format("""
                MATCH (d:Document {id: $noteId}), (n:%s {name: $name})
                MERGE (d)-[:CONTAINS]->(n)
                """, label);

        neo4jClient.query(cypher)
                .bind(noteId).to("noteId")
                .bind(node.getName()).to("name")
                .run();
    }

    /**
     * 标签白名单校验。
     *
     * 为什么必须这么做：Cypher 的标签（:Concept）和关系类型不能用参数绑定，
     * 只能字符串拼进语句里。如果直接把大模型的输出拼进去，
     * 一旦模型返回 "Concept) DELETE n //" 这种内容，就是一次 Cypher 注入。
     * 白名单是唯一安全的做法。
     */
    private String safeLabel(String type) {
        if (type != null && ALLOWED_LABELS.contains(type)) {
            return type;
        }
        return "Concept";
    }

    private String safeRelation(String relation) {
        if (relation != null && ALLOWED_RELATIONS.contains(relation)) {
            return relation;
        }
        return "RELATED_TO";
    }

    /** 给前端可视化用：查全图（先简单实现，后面做子图时再优化） */
    public List<Map<String, Object>> listAllNodes(int limit) {
        Collection<Map<String, Object>> rows = neo4jClient.query("""
                        MATCH (n)
                        RETURN id(n) AS id, labels(n) AS labels, properties(n) AS props
                        LIMIT $limit
                        """)
                .bind(limit).to("limit")
                .fetch()
                .all();

        return new ArrayList<>(rows);
    }
}