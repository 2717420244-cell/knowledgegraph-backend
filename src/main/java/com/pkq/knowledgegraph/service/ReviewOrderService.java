package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphTopology;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 复习顺序：由图的拓扑决定「先学哪个、后学哪个」。
 *
 * <p>这里只认两种有方向语义的边：{@code IS_A}（子 → 父，父是前置）与
 * {@code DEPENDS_ON}（依赖者 → 被依赖者，被依赖者是前置）。{@code RELATED_TO} 是对称的，
 * 不参与先后——把它当成「前置」会排出「A 在 B 前、B 也在 A 前」的伪顺序。
 *
 * <p>顺序的判据是「离目标有多远」：目标本身是第 0 层，它的直接前置是第 1 层，再往前是第 2 层……
 * 复习从最远的前置开始（层号大的先考），同层内按度数降序（枢纽优先），最后才是目标本身。
 * 这样得到的是「从根到目标」的一条路，而不是一堆按字母排的概念。
 *
 * <p>纯函数：只吃 {@link GraphTopology}，不碰 Neo4j，可以用一张手写的小图单测。
 */
public final class ReviewOrderService {

    /** 参与「先后」判定的关系类型 */
    public static final Set<String> ORDER_RELATIONS = Set.of("IS_A", "DEPENDS_ON");

    /** 最多往前追几层：再深就不是「复习」，是「重学」 */
    public static final int MAX_DEPTH = 4;

    private ReviewOrderService() {
    }

    /**
     * 一个待复习的概念。
     *
     * @param concept 概念名
     * @param layer   离目标几层（0 = 目标本身，越大越靠前）
     * @param degree  无向度数，用来在同层内排序
     * @param reason  为什么排在这一位（一句话，直接显示给用户）
     */
    public record Item(String concept, int layer, int degree, String reason) {
    }

    /**
     * 以 {@code target} 为终点，按「前置优先」排出一条复习队列。
     *
     * @param limit 队列长度上限（含目标本身）；&lt;1 时按 10 处理
     */
    public static List<Item> prerequisiteOrder(GraphTopology topology, String target, int limit) {
        int max = limit < 1 ? 10 : limit;
        if (topology == null || target == null || target.isBlank()) {
            return List.of();
        }
        String goal = target.trim();
        Map<String, Integer> degree = degrees(topology);
        if (!degree.containsKey(goal)) {
            return List.of();
        }

        // 前置关系：source 需要 target 时，target 是 source 的前置
        Map<String, Set<String>> prerequisites = new HashMap<>();
        for (GraphTopology.Edge edge : topology.edges()) {
            if (!ORDER_RELATIONS.contains(edge.relationship())) {
                continue;
            }
            prerequisites.computeIfAbsent(edge.source(), k -> new LinkedHashSet<>()).add(edge.target());
        }

        Map<String, Integer> layer = new HashMap<>();
        Map<String, String> parent = new HashMap<>();
        layer.put(goal, 0);
        List<String> frontier = List.of(goal);
        for (int depth = 1; depth <= MAX_DEPTH; depth++) {
            List<String> next = new ArrayList<>();
            for (String node : frontier) {
                for (String pre : prerequisites.getOrDefault(node, Set.of())) {
                    if (pre.isBlank() || layer.containsKey(pre)) {
                        continue;
                    }
                    layer.put(pre, depth);
                    parent.put(pre, node);
                    next.add(pre);
                }
            }
            if (next.isEmpty()) {
                break;
            }
            frontier = next;
        }

        List<String> concepts = new ArrayList<>(layer.keySet());
        // 层号大的先考（最远的前置先学）；同层：度数高的先考；再同分按名字，保证两次跑结果一致
        concepts.sort(Comparator
                .comparingInt((String c) -> layer.get(c)).reversed()
                .thenComparing(Comparator.comparingInt((String c) -> degree.getOrDefault(c, 0)).reversed())
                .thenComparing(Comparator.naturalOrder()));

        List<Item> items = new ArrayList<>(Math.min(max, concepts.size()));
        for (String concept : concepts) {
            if (items.size() >= max) {
                break;
            }
            int l = layer.get(concept);
            int d = degree.getOrDefault(concept, 0);
            items.add(new Item(concept, l, d, reasonOf(concept, goal, l, parent.get(concept))));
        }
        return List.copyOf(items);
    }

    private static String reasonOf(String concept, String goal, int layer, String parent) {
        if (layer == 0) {
            return "这是本局的目标概念，排在最前面学的东西都指向它";
        }
        String tail = layer == 1 ? "「" + goal + "」的直接前置" : "指向「" + goal + "」的第 " + layer + " 层前置";
        return parent == null ? tail : "「" + parent + "」需要它，所以它是" + tail;
    }

    private static Map<String, Integer> degrees(GraphTopology topology) {
        Map<String, Integer> degree = new HashMap<>();
        if (topology.nodes() != null) {
            for (String node : topology.nodes()) {
                degree.put(node, 0);
            }
        }
        if (topology.edges() != null) {
            for (GraphTopology.Edge edge : topology.edges()) {
                degree.merge(edge.source(), 1, Integer::sum);
                degree.merge(edge.target(), 1, Integer::sum);
            }
        }
        return degree;
    }

    /** 便于日志与测试：把队列压成一行 */
    public static String describe(List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (Item item : items) {
            if (sb.length() > 0) {
                sb.append(" → ");
            }
            sb.append(item.concept()).append('(').append(item.layer()).append(')');
        }
        return sb.toString();
    }
}
