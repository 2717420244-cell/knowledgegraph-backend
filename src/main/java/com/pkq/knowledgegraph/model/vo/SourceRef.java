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
     * 这条来源是怎么被找到的，决定 score 的含义：
     * <ul>
     *   <li>{@code graph} —— 图谱路径经过的实体出现在这篇笔记里，score = 片段命中实体数 ÷ 本篇相关实体数（实体覆盖率）</li>
     *   <li>{@code vector} —— 向量语义召回，score = 片段与问题的余弦相似度</li>
     *   <li>{@code both} —— 两条通路都命中了这篇笔记，score 取较大的那个</li>
     * </ul>
     * 前端据此在来源上标注「语义」，避免用户把语义召回误读成图谱证据。
     */
    private String from = "graph";

    /**
     * 匹配度，0~1。
     * 两种来源口径不同（实体覆盖率 / 余弦相似度），各自可解释、可复现，
     * 但**不能跨来源直接比较**——所以在同一个响应里两者只用于展示，不参与统一排序。
     */
    private double score;
}