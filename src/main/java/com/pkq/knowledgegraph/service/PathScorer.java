package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPath;
import com.pkq.knowledgegraph.model.vo.RelationPath;

import java.util.*;

/**
 * 链路的排序与截断（纯函数，方便单测）。
 *
 * <p>改造前链路是「按 Cypher 返回顺序取前 30 条」：谁是起点取决于实体抽取的顺序，
 * 同一个枢纽实体（Harness、知识图谱）会占满前面若干条，真正相关的那条可能排在第 20 位。
 * 这里给每条链路打分再排序，并限制同一实体的占比。
 *
 * <p>打分公式（每一项都要能在答辩里讲清物理含义）：
 * <pre>
 * score = 3.0 × 命中实体数        —— 一条链路上覆盖的问题实体越多，越贴近这个问题
 *       + 1.0 × Σ 关系权重        —— DEPENDS_ON / USED_IN / IS_A 比 RELATED_TO 更有信息量
 *       + 1.5 × 枢纽加成          —— 经过高频实体的链路更容易把主题串起来
 *       - 1.2 × (跳数 - 1)        —— 同等条件下短链优先，跳数多一分噪声
 * </pre>
 *
 * <p>跳数惩罚为什么是 1.2 而不是 1.0 以下：每多一跳最多只加 1.0（强关系权重）的收益，
 * 若惩罚小于 1.0，"多绕一个 RELATED_TO 邻居"的净收益仍然是正的，短链永远压不住长链。
 * 取 1.2 后，多一跳的弱关系净亏 0.5、强关系净亏 0.2，短链优先才真正成立。
 */
public final class PathScorer {

    /** 同一实体最多占多少条链路，防止单个枢纽把名额吃光 */
    public static final int MAX_CHAINS_PER_ANCHOR = 3;

    /** 度数达到这个值即视为「完全枢纽」，再加分也不会更高 */
    static final int HUB_DEGREE_FULL = 15;

    static final double HIT_WEIGHT = 3.0;
    static final double RELATION_WEIGHT_TOTAL = 1.0;
    static final double HUB_WEIGHT = 1.5;
    static final double HOP_PENALTY = 1.2;

    /** 关系权重：强语义关系记 1.0，泛关联记 0.7，白名单之外的类型按 0.8 兜底 */
    private static final Map<String, Double> RELATION_WEIGHTS = Map.of(
            "DEPENDS_ON", 1.0,
            "USED_IN", 1.0,
            "IS_A", 1.0,
            "RELATED_TO", 0.7);
    private static final double DEFAULT_RELATION_WEIGHT = 0.8;

    private PathScorer() {
    }

    /**
     * 打分并截断。
     *
     * @param chains     候选链路（可能含重复文本）
     * @param hitEntities 问题里命中的实体，大小写不敏感
     * @param degrees    实体名（小写）→ 度数；缺失按 0 处理
     * @param limit      最多返回几条，&lt;=0 时返回空
     */
    public static List<GraphPath> rank(List<GraphPath> chains, Collection<String> hitEntities,
                                       Map<String, Integer> degrees, int limit) {
        if (chains == null || chains.isEmpty() || limit <= 0) {
            return List.of();
        }
        Set<String> hits = new HashSet<>();
        if (hitEntities != null) {
            for (String entity : hitEntities) {
                if (entity != null && !entity.isBlank()) {
                    hits.add(normalize(entity));
                }
            }
        }
        Map<String, Integer> degreeMap = degrees == null ? Map.of() : degrees;

        // 先按分数降序，同分时短链优先，再同分按文本保证结果稳定（便于测试与复现）
        List<GraphPath> sorted = new ArrayList<>(chains);
        sorted.sort(Comparator
                .comparingDouble((GraphPath c) -> score(c, hits, degreeMap)).reversed()
                .thenComparingInt(c -> c.getEdges() == null ? 0 : c.getEdges().size())
                .thenComparing(c -> c.getText() == null ? "" : c.getText()));

        List<GraphPath> picked = new ArrayList<>();
        Set<String> seenText = new HashSet<>();
        Map<String, Integer> anchorCount = new HashMap<>();

        // 第一轮：遵守「同一实体最多 3 条」，保证榜单不被枢纽占满
        for (GraphPath chain : sorted) {
            if (picked.size() >= limit) {
                break;
            }
            String text = chain.getText() == null ? "" : chain.getText();
            if (seenText.contains(text)) {
                continue;
            }
            String anchor = anchorOf(chain);
            if (!anchor.isEmpty() && anchorCount.getOrDefault(anchor, 0) >= MAX_CHAINS_PER_ANCHOR) {
                continue;
            }
            if (!anchor.isEmpty()) {
                anchorCount.merge(anchor, 1, Integer::sum);
            }
            // 注意：seenText 必须只在「真正选中」时写入。
            // 若在跳过之前就 add，被跳过的链路会污染去重集合，第二轮就再也补不回来了。
            seenText.add(text);
            picked.add(chain);
        }

        // 第二轮：名额没用满（命中实体少时会这样）就放宽限制继续补，
        // 否则 2 个命中实体的问答只能看到 6 条链路，前端列表会显得很空
        if (picked.size() < limit) {
            for (GraphPath chain : sorted) {
                if (picked.size() >= limit) {
                    break;
                }
                String text = chain.getText() == null ? "" : chain.getText();
                if (seenText.contains(text)) {
                    continue;
                }
                seenText.add(text);
                picked.add(chain);
            }
        }
        return picked;
    }

    /** 单条链路的分数，公开给单测直接断言 */
    public static double score(GraphPath chain, Set<String> hits, Map<String, Integer> degrees) {
        if (chain == null || chain.getEdges() == null || chain.getEdges().isEmpty()) {
            return Double.NEGATIVE_INFINITY;
        }
        List<String> nodes = chain.getNodes() == null ? List.of() : chain.getNodes();

        int hitCount = 0;
        int maxDegree = 0;
        for (String node : nodes) {
            String key = normalize(node);
            if (hits.contains(key)) {
                hitCount++;
            }
            maxDegree = Math.max(maxDegree, degrees.getOrDefault(key, 0));
        }

        double relationSum = 0;
        for (RelationPath edge : chain.getEdges()) {
            relationSum += RELATION_WEIGHTS.getOrDefault(edge.getRelation(), DEFAULT_RELATION_WEIGHT);
        }

        double hub = Math.min(maxDegree / (double) HUB_DEGREE_FULL, 1.0);
        int hops = chain.getEdges().size();

        return HIT_WEIGHT * hitCount
                + RELATION_WEIGHT_TOTAL * relationSum
                + HUB_WEIGHT * hub
                - HOP_PENALTY * (hops - 1);
    }

    /** 链路的起点实体（小写），用于同一实体的名额限制 */
    static String anchorOf(GraphPath chain) {
        List<String> nodes = chain.getNodes();
        if (nodes == null || nodes.isEmpty()) {
            return "";
        }
        return normalize(nodes.get(0));
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
