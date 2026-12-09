package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

/**
 * 图谱节点，前端 D3 直接用。
 */
@Data
public class GraphNodeVO {

    /** Neo4j 的 elementId，全局唯一，前端用它做节点标识 */
    private String id;

    /** 节点标签：Concept / Person / Event（Document 不进入图谱视图） */
    private String label;

    /** 显示名称 */
    private String name;

    /** 描述 */
    private String description;

    /** 度数（连了几条边），前端用它决定节点大小 */
    private int degree;

    /**
     * 是否「本篇笔记之外」的邻居节点。
     *
     * <p>只有 `GET /api/notes/{id}/graph` 会把一跳外连邻居一起返回：
     * 不带上它们，就看不出这篇笔记提出的概念挂在整张图的哪个位置。
     */
    private boolean external;
}