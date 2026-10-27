package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规则抽取兜底的纯逻辑单测（不依赖 Spring 容器与外部服务）。
 */
class RuleBasedExtractionServiceTest {

    private final RuleBasedExtractionService service = new RuleBasedExtractionService();

    @Test
    void 应能抽取中英文术语并建立共现关系() {
        String content = """
                # RAG 入门

                RAG 是检索增强生成技术。RAG 依赖向量检索，向量检索又依赖 Embedding。

                ## 组件
                向量检索把文本转成向量后，用**余弦相似度**找最近邻。
                RAG 的检索质量依赖分块策略。
                """;

        ExtractionResult result = service.extract(content);

        // 抽到了实体
        assertFalse(result.getNodes().isEmpty(), "应抽到实体");
        assertTrue(result.getNodes().size() <= 15, "实体数不超过上限 15");

        Set<String> names = new HashSet<>();
        for (GraphNode n : result.getNodes()) {
            names.add(n.getName());
            assertEquals("Concept", n.getType());
            assertNotNull(n.getDescription());
        }

        // 高频词必然在内
        assertTrue(names.contains("RAG"), "高频英文术语 RAG 应被抽到，实际：" + names);
        assertTrue(names.contains("向量检索"), "高频中文术语应被抽到，实际：" + names);
        // 加粗词加权重收录
        assertTrue(names.contains("余弦相似度"), "加粗词应被优先收录，实际：" + names);
    }

    @Test
    void 所有边的两端必须在节点集合内() {
        String content = """
                Transformer 使用自注意力机制。自注意力机制依赖 Query Key Value。
                GPT 是解码器架构，BERT 是编码器架构。
                """;

        ExtractionResult result = service.extract(content);

        Set<String> names = new HashSet<>();
        result.getNodes().forEach(n -> names.add(n.getName()));

        for (GraphEdge e : result.getEdges()) {
            assertTrue(names.contains(e.getSource()),
                    "边 source 不在节点集: " + e.getSource());
            assertTrue(names.contains(e.getTarget()),
                    "边 target 不在节点集: " + e.getTarget());
            assertEquals("RELATED_TO", e.getRelation(), "规则抽取只产 RELATED_TO");
        }
    }

    @Test
    void 空文本与纯代码应返回空结果() {
        ExtractionResult empty = service.extract("");
        assertTrue(empty.getNodes().isEmpty());
        assertTrue(empty.getEdges().isEmpty());

        ExtractionResult codeOnly = service.extract("""
                ```java
                public class Foo { int bar() { return 1; } }
                ```
                """);
        assertTrue(codeOnly.getNodes().isEmpty(), "纯代码块不应抽到实体");
    }

    @Test
    void 停用词不应被抽为实体() {
        String content = "这个方法可以解决问题，这个问题很常见，方法有很多种。";

        ExtractionResult result = service.extract(content);
        Set<String> names = new HashSet<>();
        result.getNodes().forEach(n -> names.add(n.getName()));

        assertFalse(names.contains("这个"));
        assertFalse(names.contains("问题"));
        assertFalse(names.contains("方法"));
    }
}
