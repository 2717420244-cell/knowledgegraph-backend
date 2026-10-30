package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityNormalizerTest {

    private final EntityNormalizer normalizer = new EntityNormalizer();

    @Test
    void 同一实体的三种写法合并成一个节点() {
        ExtractionResult input = result(
                List.of(node("RAG", "Concept"), node("RAG 技术", "Concept"), node("检索增强生成", "Concept")),
                List.of(
                        edge("RAG", "DEPENDS_ON", "信息检索"),
                        edge("RAG 技术", "RELATED_TO", "大语言模型"),
                        edge("检索增强生成", "RELATED_TO", "大语言模型")));
        input.getNodes().add(node("信息检索", "Concept"));
        input.getNodes().add(node("大语言模型", "Concept"));

        ExtractionResult out = normalizer.normalize(input);

        // 三种写法 → 一个节点，名字取词典里的规范名；加上另外两个实体共 3 个节点
        assertEquals(3, out.getNodes().size());
        assertEquals(1, out.getNodes().stream().filter(n -> "RAG".equals(n.getName())).count());
        assertEquals(0, out.getNodes().stream().filter(n -> "RAG 技术".equals(n.getName())).count());
        assertEquals(0, out.getNodes().stream().filter(n -> "检索增强生成".equals(n.getName())).count());

        // 两条指向同一对实体的 RELATED_TO 边被去重
        assertEquals(2, out.getEdges().size());
        assertTrue(out.getEdges().stream().allMatch(e -> "RAG".equals(e.getSource())));
    }

    @Test
    void 相关但语义不同的实体不被误合并() {
        ExtractionResult input = result(
                List.of(node("Transformer", "Concept"), node("自注意力", "Concept")),
                List.of(edge("Transformer", "USED_IN", "自注意力")));

        ExtractionResult out = normalizer.normalize(input);

        assertEquals(2, out.getNodes().size());
        assertEquals(1, out.getEdges().size());
        assertEquals("Transformer", out.getEdges().get(0).getSource());
        assertEquals("自注意力", out.getEdges().get(0).getTarget());
    }

    @Test
    void 大小写全角与空格差异会被合并() {
        ExtractionResult input = result(
                List.of(node("ＬＬＭ", "Concept"), node(" llm ", "Concept"), node("大模型", "Concept")),
                List.of());

        ExtractionResult out = normalizer.normalize(input);

        assertEquals(1, out.getNodes().size());
        assertEquals("大语言模型", out.getNodes().get(0).getName());
    }

    @Test
    void 合并后产生的自环被丢弃() {
        ExtractionResult input = result(
                List.of(node("RAG", "Concept"), node("检索增强生成", "Concept")),
                List.of(edge("RAG", "RELATED_TO", "检索增强生成")));

        ExtractionResult out = normalizer.normalize(input);

        assertEquals(1, out.getNodes().size());
        assertTrue(out.getEdges().isEmpty());
    }

    @Test
    void 描述保留最长的一条() {
        GraphNode shortOne = node("RAG", "Concept");
        shortOne.setDescription("检索增强生成");
        GraphNode longOne = node("检索增强生成", "Concept");
        longOne.setDescription("检索增强生成：先检索外部知识，再交给大模型生成答案");

        ExtractionResult out = normalizer.normalize(result(List.of(shortOne, longOne), List.of()));

        assertEquals(1, out.getNodes().size());
        assertEquals("检索增强生成：先检索外部知识，再交给大模型生成答案", out.getNodes().get(0).getDescription());
    }

    @Test
    void 词典外的实体保持原样() {
        ExtractionResult input = result(
                List.of(node("Milvus", "Concept"), node("向量数据库", "Concept")),
                List.of(edge("Milvus", "IS_A", "向量数据库")));

        ExtractionResult out = normalizer.normalize(input);

        assertEquals(2, out.getNodes().size());
        assertEquals("Milvus", out.getEdges().get(0).getSource());
        // "向量数据库" 是词典里的规范名，不会被拆开或改写
        assertEquals("向量数据库", out.getNodes().get(1).getName());
    }

    @Test
    void 名字过短或为空的节点被丢弃且不留悬空边() {
        ExtractionResult input = result(
                List.of(node("A", "Concept"), node("  ", "Concept")),
                List.of(edge("A", "RELATED_TO", "A")));

        ExtractionResult out = normalizer.normalize(input);

        assertTrue(out.getNodes().isEmpty());
        assertTrue(out.getEdges().isEmpty());
    }

    @Test
    void 归组键把同义写法归到一起() {
        assertEquals(normalizer.groupKey("RAG 技术"), normalizer.groupKey("检索增强生成"));
        assertEquals(normalizer.groupKey("大模型"), normalizer.groupKey("LLM"));
        assertNotEquals(normalizer.groupKey("Transformer"), normalizer.groupKey("自注意力"));
        assertEquals("", normalizer.groupKey("  "));
    }

    @Test
    void 空结果不报错() {
        assertNull(normalizer.normalize(null));
        ExtractionResult empty = result(List.of(), List.of());
        assertEquals(0, normalizer.normalize(empty).getNodes().size());
    }

    // ==================== 构造辅助 ====================

    private static ExtractionResult result(List<GraphNode> nodes, List<GraphEdge> edges) {
        ExtractionResult result = new ExtractionResult();
        result.getNodes().addAll(nodes);
        result.getEdges().addAll(edges);
        return result;
    }

    private static GraphNode node(String name, String type) {
        GraphNode node = new GraphNode();
        node.setName(name);
        node.setType(type);
        return node;
    }

    private static GraphEdge edge(String source, String relation, String target) {
        GraphEdge edge = new GraphEdge();
        edge.setSource(source);
        edge.setRelation(relation);
        edge.setTarget(target);
        return edge;
    }
}
