package com.pkq.knowledgegraph.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.pkq.knowledgegraph.model.entity.GraphCorrection;
import com.pkq.knowledgegraph.mapper.GraphCorrectionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 人工纠错登记表（MySQL graph_correction）。
 *
 * <p>四个写入口对应图谱页的四个纠错操作（改类型/删边/删点/合并），
 * 在 Neo4j 变更**成功之后**登记 —— 先改图再登记，登记失败最多是
 * 「这次纠错重解析会复活」（回到 F-10 旧行为），不会让用户看到假成功；
 * 反过来先登记再改图，改图失败会留下挡不住任何事的幽灵记录。
 *
 * <p>重复登记直接跳过：同一条边被删两次（比如改类型改回去又改过来）
 * 语义相同，表里留一条就够，省得 selectList 越滚越大。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphCorrectionService {

    private final GraphCorrectionMapper mapper;

    /** 删边 / 改类型的旧边：三要素精确登记 */
    public void recordEdgeDelete(String source, String relation, String target, Long userId) {
        insertIfAbsent(edgeCorrection(source, relation, target, userId), userId);
    }

    /** 删实体节点 */
    public void recordNodeDelete(String name, Long userId) {
        GraphCorrection c = base(GraphCorrection.KIND_NODE_DELETE, userId);
        c.setSource(name);
        insertIfAbsent(c, userId);
    }

    /** 合并实体：from 并入 to */
    public void recordNodeMerge(String from, String to, Long userId) {
        GraphCorrection c = base(GraphCorrection.KIND_NODE_MERGE, userId);
        c.setSource(from);
        c.setMergedInto(to);
        insertIfAbsent(c, userId);
    }

    /** 某用户的全部纠错意图。重解析前一次性读出做过滤。 */
    public List<GraphCorrection> loadFor(Long userId) {
        return mapper.selectList(Wrappers.<GraphCorrection>lambdaQuery()
                .eq(GraphCorrection::getUserId, userId));
    }

    private GraphCorrection edgeCorrection(String source, String relation, String target, Long userId) {
        GraphCorrection c = base(GraphCorrection.KIND_EDGE_DELETE, userId);
        c.setSource(source);
        c.setRelation(relation);
        c.setTarget(target);
        return c;
    }

    private GraphCorrection base(String kind, Long userId) {
        GraphCorrection c = new GraphCorrection();
        c.setUserId(userId);
        c.setKind(kind);
        return c;
    }

    private void insertIfAbsent(GraphCorrection c, Long userId) {
        var query = Wrappers.<GraphCorrection>lambdaQuery()
                .eq(GraphCorrection::getUserId, userId)
                .eq(GraphCorrection::getKind, c.getKind())
                .eq(GraphCorrection::getSource, c.getSource());
        if (c.getRelation() != null) {
            query.eq(GraphCorrection::getRelation, c.getRelation());
        }
        if (c.getTarget() != null) {
            query.eq(GraphCorrection::getTarget, c.getTarget());
        }
        if (c.getMergedInto() != null) {
            query.eq(GraphCorrection::getMergedInto, c.getMergedInto());
        }
        if (mapper.selectCount(query) > 0) {
            return;
        }
        mapper.insert(c);
        log.info("纠错已登记: kind={}, source={}, relation={}, target={}, mergedInto={}, userId={}",
                c.getKind(), c.getSource(), c.getRelation(), c.getTarget(), c.getMergedInto(), userId);
    }
}
