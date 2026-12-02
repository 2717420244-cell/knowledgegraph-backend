package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 主题聚簇：把「一片 459 个概念」变成「N 个主题」。
 *
 * <p>为什么用标签传播（Label Propagation）而不是 Louvain / GDS：
 * 它不装任何插件（Neo4j Community 没有 GDS），是纯 Java O(V+E) 实现，
 * 459 节点 / 589 边毫秒级出结果；同一份图两次调用结果**完全一致**
 * （平局取字典序小的标签），可复现——答辩被问「主题是怎么聚出来的」，
 * 答案是一段能指着讲的代码，而不是一个黑盒库。
 *
 * <p>口径与 {@code GraphGapService} 一致：只吃实体间关系（不含 CONTAINS），
 * 邻接用 Set 去重，孤立节点不参与聚簇（归入「未归类」）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphTopicService {

    private final Neo4jGraphService neo4jGraphService;

    public GraphTopicsVO topics(Long ownerId) {
        long start = System.currentTimeMillis();
        GraphTopicsVO result = GraphTopicAlgorithm.cluster(
                neo4jGraphService.loadTopology(ownerId));
        log.info("topic clustering: {} nodes, {} clusters, cost {}ms",
                result.getNodeCount(), result.getClusterCount(), System.currentTimeMillis() - start);
        return result;
    }
}
