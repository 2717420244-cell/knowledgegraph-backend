package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPathVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 学习路径服务：把「我想学会 X」翻译成「先学这些」。
 *
 * <p>与 {@code GraphGapService}/{@code GraphTopicService} 同一模式：
 * 数据加载交给 Neo4jGraphService，算法是纯函数 {@link GraphPathAlgorithm}，
 * 合成图可以直接单测，不需要起 Neo4j。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphPathService {

    private final Neo4jGraphService neo4jGraphService;

    public GraphPathVO path(Long ownerId, String target) {
        long start = System.currentTimeMillis();
        GraphPathVO result = GraphPathAlgorithm.path(
                neo4jGraphService.loadTopology(ownerId), target);
        log.info("learning path for '{}': {} prerequisites, cost {}ms",
                result.getTarget(), result.getPrerequisiteCount(),
                System.currentTimeMillis() - start);
        return result;
    }
}
