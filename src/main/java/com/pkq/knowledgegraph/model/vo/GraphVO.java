package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一张图 = 节点集合 + 边集合。
 */
@Data
public class GraphVO {

    private List<GraphNodeVO> nodes = new ArrayList<>();

    private List<GraphEdgeVO> edges = new ArrayList<>();

    /** 图里一共有多少实体节点（可能远大于 nodes.size()） */
    private int totalNodes;

    /** 是否因为节点过多做了截断：true 时 nodes 只包含关联度最高的一批 */
    private boolean truncated;
}