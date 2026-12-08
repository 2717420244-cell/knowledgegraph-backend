package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPathVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 学习路径服务：把「我想学会 X」翻译成「先学这些」。
 *
 * <p>与 {@code GraphGapService}/{@code GraphTopicService} 同一模式：
 * 数据加载交给 Neo4jGraphService，算法是纯函数 {@link GraphPathAlgorithm}，
 * 合成图可以直接单测，不需要起 Neo4j。
 *
 * <p>路径生成后额外贴上掌握度：只给「先学什么」而不给「哪些已经会了」，
 * 用户仍要自己判断该从哪一步开始——这一步的数据来自复习记录（MasteryQuery），
 * 不调大模型、不影响路径本身的结构。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphPathService {

    private final Neo4jGraphService neo4jGraphService;
    private final MasteryQuery masteryQuery;

    public GraphPathVO path(Long ownerId, String target) {
        long start = System.currentTimeMillis();
        GraphPathVO result = GraphPathAlgorithm.path(
                neo4jGraphService.loadTopology(ownerId), target);
        attachMastery(ownerId, result);
        log.info("learning path for '{}': {} prerequisites, {} tested/mastered, cost {}ms",
                result.getTarget(), result.getPrerequisiteCount(),
                result.getTestedSteps() + "/" + result.getMasteredSteps(),
                System.currentTimeMillis() - start);
        return result;
    }

    private void attachMastery(Long ownerId, GraphPathVO result) {
        Map<String, MasteryQuery.Mastery> byConcept = masteryQuery.byConcept(ownerId);
        result.setTargetMastery(toVO(byConcept.get(result.getTarget())));

        List<GraphPathVO.Step> steps = result.getSteps() == null ? List.of() : result.getSteps();
        int tested = 0;
        int mastered = 0;
        for (GraphPathVO.Step step : steps) {
            GraphPathVO.Mastery mastery = toVO(byConcept.get(step.getName()));
            step.setMastery(mastery);
            if (mastery.getTotal() > 0) {
                tested++;
            }
            if (mastery.mastered()) {
                mastered++;
            }
        }
        result.setTestedSteps(tested);
        result.setMasteredSteps(mastered);
    }

    private static GraphPathVO.Mastery toVO(MasteryQuery.Mastery mastery) {
        if (mastery == null) {
            return GraphPathVO.Mastery.untested();
        }
        return GraphPathVO.Mastery.of(mastery.level(), mastery.rate(), mastery.total(), mastery.correct());
    }
}
