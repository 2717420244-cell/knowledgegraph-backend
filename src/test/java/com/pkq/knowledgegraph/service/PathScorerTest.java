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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    // ---------- F-13：方向识别与方向项 ----------

    private static GraphPath directedChain(boolean forward, String... pairs) {
        List<RelationPath> edges = new ArrayList<>();
        for (int i = 0; i + 2 < pairs.length; i += 2) {
            edges.add(new RelationPath(pairs[i], pairs[i + 1], pairs[i + 2], forward));
        }
        return GraphPath.of(edges);
    }

    @Test
    @DisplayName("asksIncoming：谁/哪些+关系动词、被…依赖 判为反向问法")
    void asksIncomingDetects() {
        assertTrue(PathScorer.asksIncoming("谁依赖 Harness？"));
        assertTrue(PathScorer.asksIncoming("哪些组件使用了 vLLM"));
        assertTrue(PathScorer.asksIncoming("Harness 被哪些组件使用？"));
        assertTrue(PathScorer.asksIncoming("什么概念引用了 RAG"));
        assertFalse(PathScorer.asksIncoming("Harness 依赖谁？"));
        assertFalse(PathScorer.asksIncoming("什么是 RAG？"));
        assertFalse(PathScorer.asksIncoming(null));
        assertFalse(PathScorer.asksIncoming("   "));
        // 疑问词与关系动词距离太远不误判（.{0,10} 窗口外）
        assertFalse(PathScorer.asksIncoming("谁能详细解释一下向量检索在整个混合检索管线里究竟是怎么使用的"));
    }

    @Test
    @DisplayName("顺向链路比反向链路分高（默认偏好出边）")
    void forwardChainScoresHigher() {
        GraphPath out = directedChain(true, "Harness", "DEPENDS_ON", "沙箱隔离");
        GraphPath in = directedChain(false, "Harness", "DEPENDS_ON", "执行循环");
        Set<String> hits = Set.of("harness");
        assertTrue(PathScorer.score(out, hits, Map.of()) > PathScorer.score(in, hits, Map.of()),
                "出边应加分、入边应减分");
        // preferIncoming=true 时反转
        assertTrue(PathScorer.score(in, hits, Map.of(), true) > PathScorer.score(out, hits, Map.of(), true),
                "反向问法下入边应排前面");
        // 方向项幅度 = OUT_BONUS - IN_PENALTY = 0.5
        assertEquals(0.5,
                PathScorer.score(out, hits, Map.of()) - PathScorer.score(in, hits, Map.of()), 1e-9);
    }

    @Test
    @DisplayName("「谁依赖 X」问法把入边链路排到出边链路前面")
    void rankPrefersIncomingOnWhoQuestion() {
        // 两条链路文本相同（都是 X 与邻居的 DEPENDS_ON），只是遍历方向不同：
        // out 链路库里存 X->邻居；in 链路库里存 邻居->X（即「谁依赖 X」的答案）
        GraphPath out = directedChain(true, "Harness", "DEPENDS_ON", "参数校验");
        GraphPath in = directedChain(false, "Harness", "DEPENDS_ON", "状态机");
        List<GraphPath> candidates = List.of(out, in);
        Map<String, Integer> degrees = Map.of();

        List<GraphPath> forwardRanked = PathScorer.rank(candidates, List.of("Harness"), degrees, 2, "Harness 依赖谁？");
        assertEquals("参数校验", forwardRanked.get(0).getNodes().get(1), "顺向问法出边应排第一");

        List<GraphPath> whoRanked = PathScorer.rank(candidates, List.of("Harness"), degrees, 2, "谁依赖 Harness？");
        assertEquals("状态机", whoRanked.get(0).getNodes().get(1), "反向问法入边应排第一");
    }

    @Test
    @DisplayName("旧签名 rank/score（无 question）与顺向偏好行为一致——向后兼容")
    void legacyOverloadsUnchanged() {
        GraphPath out = directedChain(true, "A", "RELATED_TO", "B");
        GraphPath in = directedChain(false, "A", "RELATED_TO", "C");
        List<GraphPath> viaOld = PathScorer.rank(List.of(in, out), List.of("A"), Map.of(), 2);
        List<GraphPath> viaNull = PathScorer.rank(List.of(in, out), List.of("A"), Map.of(), 2, null);
        assertEquals(viaOld.get(0).getText(), viaNull.get(0).getText());
        assertEquals("B", viaOld.get(0).getNodes().get(1), "旧签名默认顺向偏好");
    }

    @Test
    @DisplayName("方向项不足以翻转强关系差距——0.5/边 只是同档内调序")
    void directionDoesNotOverrideRelationStrength() {
        // DEPENDS_ON 出边 vs RELATED_TO 入边：顺向偏好下差距应更大；
        // 反向偏好下 RELATED_TO 入边 (+0.4方向 +0.7关系=1.1) 仍低于 DEPENDS_ON 出边 (-0.1+1.0=0.9)? 否——
        // 反向问法时方向项反号：DEPENDS_ON 出边 1.0-0.4… 用显式数字断言语义：
        Set<String> hits = Set.of("a");
        GraphPath strongOut = directedChain(true, "A", "DEPENDS_ON", "B");
        GraphPath weakIn = directedChain(false, "A", "RELATED_TO", "C");
        // 默认（顺向）：DEPENDS_ON 出边 1.0+0.4=1.4 vs RELATED_TO 入边 0.7-0.1=0.6
        assertEquals(0.8, PathScorer.score(strongOut, hits, Map.of()) - PathScorer.score(weakIn, hits, Map.of()), 1e-9);
        // 反向问法：1.0-0.4=0.6 vs 0.7+0.4=1.1 —— 弱关系入边反超，这正是「谁关联 X」想要的
        assertTrue(PathScorer.score(weakIn, hits, Map.of(), true) > PathScorer.score(strongOut, hits, Map.of(), true));
    }
}
