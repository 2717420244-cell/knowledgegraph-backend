package com.pkq.knowledgegraph.model.dto;

import lombok.Data;

/**
 * 大模型抽出来的一条关系（图谱里的一条边）。
 */
@Data
public class GraphEdge {

    /** 源实体名称，必须能在 nodes 里找到 */
    private String source;

    /** 目标实体名称，必须能在 nodes 里找到 */
    private String target;

    /** 关系类型：DEPENDS_ON / RELATED_TO / IS_A / USED_IN / CREATED_BY */
    private String relation;
}