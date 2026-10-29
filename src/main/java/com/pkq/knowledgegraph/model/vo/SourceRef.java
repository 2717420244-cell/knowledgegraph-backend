package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 答案的引用来源：这条答案出自哪篇笔记、涉及哪些实体。
 */
@Data
public class SourceRef {

    private Long noteId;

    private String noteTitle;

    /** 这篇笔记里跟本次问答相关的实体 */
    private List<String> relatedEntities = new java.util.ArrayList<>();

    /** 命中的原文片段（截断至 200 字，取不到时为 null） */
    private String snippet;

    /** 片段在笔记正文中的起始偏移 */
    private Integer snippetStart;

    /** 片段里实际出现的实体（比 relatedEntities 更精确，可能为子集） */
    private List<String> matchedEntities = new java.util.ArrayList<>();

    /**
     * 匹配度 = 片段命中实体数 ÷ 本篇相关实体数，0~1。
     * 注意这不是向量余弦相似度——本系统没有向量检索，这里的分数是实体覆盖率，可解释、可复现。
     */
    private double score;
}