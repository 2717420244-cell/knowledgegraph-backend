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
}