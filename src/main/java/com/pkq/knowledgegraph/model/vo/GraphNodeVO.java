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
}