package com.pkq.knowledgegraph.model.dto;

import lombok.Data;

/**
 * 大模型抽出来的一个实体（图谱里的一个节点）。
 */
@Data
public class GraphNode {

    /** 实体名称，例如 "RAG"、"向量数据库" */
    private String name;

    /** 实体类型：Concept / Person / Event / Document */
    private String type;

    /** 一句话描述 */
    private String description;
}