package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphGapsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 断层诊断的纯逻辑测试：喂合成图，断言四类缺口。
 *
 * <p>合成图的形状是刻意挑的：
 * <pre>
 *   A - B - C        C - D        D - E        E - F        F - D   （主图，6 个点）
 *   \_____/          （三角形）    D 与 E/F 构成三角形
 *   H - I                                                  （2 点的碎片）
 *   G                                                     （孤立点）
 * </pre>
 * 期望：完全孤立 1（G 度 0）、单线概念 2（H/I 度 1）、割点 2（C 与 D，各切 2 块）、
 * 碎片 1（H-I）、被提到却没连按笔记篇数排序。
 */
class GraphGapServiceTest {

    private static GraphTopology sample() {
        return new GraphTopology(
                List.of("A", "B", "C", "D", "E", "F", "G", "H", "I"),
                List.of(
                        new GraphTopology.Edge("A", "RELATED_TO", "B"),
                        new GraphTopology.Edge("B", "RELATED_TO", "C"),
                        new GraphTopology.Edge("C", "RELATED_TO", "A"),
                        new GraphTopology.Edge("C", "DEPENDS_ON", "D"),
                        new GraphTopology.Edge("D", "DEPENDS_ON", "E"),
                        new GraphTopology.Edge("E", "DEPENDS_ON", "F"),
                        new GraphTopology.Edge("F", "DEPENDS_ON", "D"),
                        new GraphTopology.Edge("H", "RELATED_TO", "I")
                ),
                Map.of("A", 5, "B", 1, "C", 3, "D", 1, "E", 4, "F", 1, "G", 2, "H", 1, "I", 1)
        );
    }

    @Test
    void countsNodesAndEdges() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 20);
        assertEquals(9, gaps.getNodeCount());
        assertEquals(8, gaps.getEdgeCount());
    }

    @Test
    void findsIsolatedAndDanglingNodes() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 20);
        assertEquals(1, gaps.getIsolatedTotal(), "只有度 0 的 G 算完全孤立");
        assertEquals("G", gaps.getIsolated().get(0).getName());
        assertEquals(2, gaps.getLeafCount(), "H/I 度 1，归入单线概念而不是孤立");
        assertFalse(gaps.getIsolated().stream().anyMatch(n -> n.getName().equals("H")));
    }

    @Test
    void findsMentionedButNotLinked() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 20);
        List<String> names = gaps.getUnderlinked().stream().map(GraphGapsVO.UnderlinkedNode::getName).toList();
        assertTrue(names.indexOf("A") < names.indexOf("E"), "5 篇提到的 A 应排在 4 篇的 E 前面");
        assertTrue(names.contains("G"), "G 被 2 篇提到却没有任何连接，应入选");
        assertFalse(names.contains("C"), "C 度数为 3，不算「没连起来」");
    }

    @Test
    void findsArticulationPoints() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 20);
        List<String> names = gaps.getCutPoints().stream().map(GraphGapsVO.CutPoint::getName).toList();
        assertEquals(2, gaps.getCutPointTotal(), "只有 C 和 D 是割点");
        assertTrue(names.contains("C"));
        assertTrue(names.contains("D"));
        gaps.getCutPoints().forEach(cp -> assertEquals(2, cp.getParts(), "去掉后都应断成 2 块"));
        assertFalse(names.contains("E"), "E 在三角形里，删掉它图仍连通");
    }

    @Test
    void findsSmallComponents() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 20);
        assertEquals(1, gaps.getSmallComponentTotal(), "只有 H-I 这块碎片（大小 2）");
        GraphGapsVO.Component component = gaps.getSmallComponents().get(0);
        assertEquals(2, component.getSize());
        assertTrue(component.getNames().containsAll(List.of("H", "I")));
    }

    @Test
    void truncatesDetailsButKeepsRealTotal() {
        GraphGapsVO gaps = GraphGapService.analyze(sample(), 1);
        assertEquals(1, gaps.getIsolated().size());
        assertEquals(1, gaps.getIsolatedTotal(), "截断的是明细，不是总数");
        assertEquals(2, gaps.getLeafCount());
    }

    @Test
    void handlesEmptyGraph() {
        GraphGapsVO gaps = GraphGapService.analyze(new GraphTopology(List.of(), List.of(), Map.of()), 20);
        assertEquals(0, gaps.getNodeCount());
        assertEquals(0, gaps.getEdgeCount());
        assertTrue(gaps.getIsolated().isEmpty());
        assertTrue(gaps.getCutPoints().isEmpty());
    }

    @Test
    void ignoresEdgesToUnknownNodes() {
        GraphTopology broken = new GraphTopology(List.of("A", "B"),
                List.of(new GraphTopology.Edge("A", "RELATED_TO", "B"),
                        new GraphTopology.Edge("A", "RELATED_TO", "幽灵")),
                Map.of());
        GraphGapsVO gaps = GraphGapService.analyze(broken, 20);
        assertEquals(2, gaps.getEdgeCount(), "边数按原始输入统计（含指向不存在节点的边）");
        assertEquals(0, gaps.getIsolatedTotal(), "A、B 各连一根线，不算完全孤立");
        assertEquals(2, gaps.getLeafCount(), "A、B 都归入单线概念");
    }
}
