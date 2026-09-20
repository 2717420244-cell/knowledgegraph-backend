package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

/**
 * 图谱关系（边）。source / target 是节点的 elementId。
 */
@Data
public class GraphEdgeVO {

    private String source;

    private String target;

    /** 关系类型：DEPENDS_ON / RELATED_TO / ... */
    private String relation;
}