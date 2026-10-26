package com.pkq.knowledgegraph.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 知识图谱中的一条关系路径，用于组装上下文。
 */
@Data
@AllArgsConstructor
public class RelationPath {

    private String source;

    private String relation;

    private String target;

    /** 前端展示用："RAG -[DEPENDS_ON]-> 向量检索" */
    public String toText() {
        return source + " -[" + relation + "]-> " + target;
    }
}