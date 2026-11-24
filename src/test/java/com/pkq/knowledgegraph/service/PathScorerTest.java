package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPath;
import com.pkq.knowledgegraph.model.vo.RelationPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PathScorer} 的纯逻辑断言。
 *
 * <p>这些用例锁住的是「排序规则本身」，不依赖数据库：
 * 只要权重被谁改了一行，这里就会红。端到端的召回率提升在 R01–R08 里验。
 */
class PathScorerTest {

    private static GraphPath chain(String... pairs) {
        // pairs 形如 "RAG", "DEPENDS_ON", "分块", "RELATED_TO", "向量检索"
        List<RelationPath> edges = new ArrayList<>();
        for (int i = 0; i + 2 < pairs.length; i += 2) {
            edges.add(new RelationPath(pairs[i], pairs[i + 1], pairs[i + 2], true));
        }
        return GraphPath.of(edges);
    }

    @Test
    @DisplayName("命中实体越多分越高")
    void hitEntitiesDominate() {
        GraphPath twoHits = chain("RAG", "DEPENDS_ON", "分块");
        GraphPath oneHit = chain("RAG", "DEPENDS_ON", "向量检索");
        Set<String> hits = Set.of("rag", "分块");
        double a = PathScorer.score(twoHits, hits, Map.of());
        double b = PathScorer.score(oneHit, hits, Map.of());
        assertTrue(a > b, "两个命中实体应高于一个，实际 " + a + " vs " + b);
    }

    @Test
    @DisplayName("DEPENDS_ON 比 RELATED_TO 更有信息量")
    void strongRelationBeatsWeak() {
        GraphPath strong = chain("A", "DEPENDS_ON", "B");
        GraphPath weak = chain("A", "RELATED_TO", "B");
        Set<String> hits = Set.of("a", "b");
        assertTrue(PathScorer.score(strong, hits, Map.of()) > PathScorer.score(weak, hits, Map.of()));
    }

    @Test
    @DisplayName("经过高 degree 实体的链路有枢纽加成")
    void hubBonus() {
        GraphPath path = chain("A", "DEPENDS_ON", "B");
        Set<String> hits = Set.of("a", "b");
        double cold = PathScorer.score(path, hits, Map.of("a", 1, "b", 1));
        double hot = PathScorer.score(path, hits, Map.of("a", 30, "b", 1));
        assertTrue(hot > cold, "枢纽应加分，实际 " + hot + " vs " + cold);
        // 度数封顶：再大也不会无限加
        double hotter = PathScorer.score(path, hits, Map.of("a", 999, "b", 1));
        assertEquals(hot, hotter, 1e-9);
    }

    @Test
    @DisplayName("同等条件下两跳优先于三跳")
    void hopPenalty() {
        GraphPath one = chain("A", "RELATED_TO", "B");
        GraphPath two = chain("A", "RELATED_TO", "B", "RELATED_TO", "C");
        Set<String> hits = Set.of("a", "b");
        assertTrue(PathScorer.score(one, hits, Map.of()) > PathScorer.score(two, hits, Map.of()),
                "多绕一跳的弱关系链路应更低分");
    }

    @Test
    @DisplayName("排序后按 limit 截断，且去重")
    void rankLimits() {
        List<GraphPath> candidates = List.of(
                chain("RAG", "DEPENDS_ON", "分块"),
                chain("RAG", "DEPENDS_ON", "重排"),
                chain("RAG", "RELATED_TO", "向量检索"),
                chain("RAG", "RELATED_TO", "重排")); // 与第二条文本相同，应被去重
        List<GraphPath> ranked = PathScorer.rank(candidates, List.of("RAG"), Map.of("rag", 29), 2);
        assertEquals(2, ranked.size());
        assertTrue(ranked.get(0).getText().contains("DEPENDS_ON"), "强关系应排在前");
    }

    @Test
    @DisplayName("同一实体最多占 3 条，第 4 条起让位给其他实体")
    void anchorDiversity() {
        List<GraphPath> candidates = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            candidates.add(chain("知识图谱", "RELATED_TO", "邻居" + i));
        }
        candidates.add(chain("实体消歧", "DEPENDS_ON", "知识图谱"));
        List<GraphPath> ranked = PathScorer.rank(candidates, List.of("实体消歧", "知识图谱"),
                Map.of("知识图谱", 30), 4);

        assertEquals(4, ranked.size());
        long anchorCount = ranked.stream()
                .filter(c -> "知识图谱".equals(c.getNodes().get(0)))
                .count();
        assertTrue(anchorCount <= PathScorer.MAX_CHAINS_PER_ANCHOR,
                "名额紧张时知识图谱起点应最多 3 条，实际 " + anchorCount);
        assertTrue(ranked.stream().anyMatch(c -> "实体消歧".equals(c.getNodes().get(0))),
                "另一个起点的链路应进入前 4");
    }

    @Test
    @DisplayName("名额没用满时放宽限制，不把链路截成个位数")
    void fillsRemainingSlots() {
        List<GraphPath> candidates = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            candidates.add(chain("MCP", "RELATED_TO", "邻居" + i));
        }
        List<GraphPath> ranked = PathScorer.rank(candidates, List.of("MCP"), Map.of(), 8);
        assertEquals(8, ranked.size(), "单一实体也应能填满 8 个名额");
    }
}
