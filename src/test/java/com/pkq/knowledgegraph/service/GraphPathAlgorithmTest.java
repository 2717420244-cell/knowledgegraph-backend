package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPathVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 学习路径的纯逻辑测试：口径（只沿 DEPENDS_ON / IS_A）、方向（target 是前置）、确定性。
 *
 * <p>这里守的是「和自测的顺序同一套口径」这件事：概念页的学习路径与
 * {@code ReviewOrderService} 的按顺序复习如果只差一种边，同一张图会给出两种先后，
 * 答辩时被问「为什么这里说先学 A、自测却先问 B」就说不清了。
 */
class GraphPathAlgorithmTest {

    private static GraphTopology graph(List<GraphTopology.Edge> edges, String... nodes) {
        return new GraphTopology(List.of(nodes), edges, Map.of());
    }

    @Test
    void dependsOnIsPrerequisite() {
        // 大语言模型 -[DEPENDS_ON]-> Transformer 读作「大语言模型依赖 Transformer」：先学 Transformer
        GraphPathVO vo = GraphPathAlgorithm.path(graph(List.of(
                new GraphTopology.Edge("大语言模型", "DEPENDS_ON", "Transformer")
        ), "Transformer", "大语言模型"), "大语言模型");

        assertEquals(1, vo.getPrerequisiteCount(), "前置数量不含目标本身");
        assertEquals(1, vo.getSteps().size(), "steps 只装前置，目标单独由 targetMastery 表达");
        assertEquals("Transformer", vo.getSteps().get(0).getName(), "最前面的应该是前置");
        assertEquals(0, vo.getSteps().get(0).getLevel());
    }

    @Test
    void isATreatedAsPrerequisite() {
        // LoRA -[IS_A]-> 参数高效微调：不讲清上位概念，LoRA 这个下位概念也讲不清
        GraphPathVO vo = GraphPathAlgorithm.path(graph(List.of(
                new GraphTopology.Edge("LoRA", "IS_A", "参数高效微调")
        ), "LoRA", "参数高效微调"), "LoRA");

        assertEquals(1, vo.getPrerequisiteCount(), "IS_A 也要算前置，与自测的顺序口径一致");
        assertEquals("参数高效微调", vo.getSteps().get(0).getName());
    }

    @Test
    void relatedToIgnored() {
        GraphPathVO vo = GraphPathAlgorithm.path(graph(List.of(
                new GraphTopology.Edge("RAG", "RELATED_TO", "知识图谱")
        ), "RAG", "知识图谱"), "RAG");

        assertEquals(0, vo.getPrerequisiteCount(), "RELATED_TO 没有先后语义，不该进路径");
        assertTrue(vo.getSteps().isEmpty(), "只有 RELATED_TO 时没有前置可排");
    }

    @Test
    void unknownTargetReturnsEmpty() {
        GraphPathVO vo = GraphPathAlgorithm.path(graph(List.of(), "A"), "不存在的概念");

        assertTrue(vo.getSteps().isEmpty());
        assertEquals("不存在的概念", vo.getTarget());
    }

    @Test
    void cycleDoesNotHang() {
        GraphPathVO vo = GraphPathAlgorithm.path(graph(List.of(
                new GraphTopology.Edge("A", "DEPENDS_ON", "B"),
                new GraphTopology.Edge("B", "DEPENDS_ON", "A")
        ), "A", "B"), "A");

        assertEquals(1, vo.getPrerequisiteCount(), "成环也要给出路径，只是标记出环");
        assertEquals(1, vo.getSteps().size());
        assertFalse(vo.getCycles().isEmpty(), "环要记下来，前端才能提示「这几个概念互相依赖」");
    }
}
