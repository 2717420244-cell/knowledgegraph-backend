package com.pkq.knowledgegraph.model.vo;

import java.util.List;
import java.util.Map;

/**
 * 一张图谱的「裸拓扑」：节点、实体间边、每个概念被几篇笔记提到。
 *
 * <p>只装结构，不带任何展示字段——缺口分析（{@code GraphGapService}）需要的是
 * 图算法能直接吃的形状，而不是前端要的 VO。把两者分开的好处是：
 * 分析逻辑可以用一个合成图在单测里跑，不需要 Neo4j。
 *
 * @param nodes     实体名（已 trim）
 * @param edges     实体间的关系（不含 Document -[:CONTAINS]-> 实体 这类「出自笔记」边）
 * @param docCounts 概念名 → 指向它的笔记篇数
 */
public record GraphTopology(List<String> nodes,
                            List<Edge> edges,
                            Map<String, Integer> docCounts) {

    /** 一条边。关系类型目前不参与缺口计算，保留是为了日志与后续扩展。 */
    public record Edge(String source, String relationship, String target) {
    }
}
