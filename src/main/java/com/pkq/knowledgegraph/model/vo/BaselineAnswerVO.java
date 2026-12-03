package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 「朴素文本 RAG」基线的回答（实验用，不是产品功能）。
 *
 * <p>存在的唯一目的：60 题对比实验里要有一个不经过知识图谱、只做
 * 「切块 + 向量召回 + 生成」的对照组，用来回答「没有图谱会差多少」。</p>
 */
@Data
public class BaselineAnswerVO {

    /** 检索模式，目前只有 vector（切块 + 向量召回 + 生成） */
    private String mode;

    /** 基线模型的回答 */
    private String answer;

    /** 召回的片段数 */
    private int hitCount;

    /** 召回的片段（按相似度降序） */
    private List<Hit> hits = new ArrayList<>();

    @Data
    public static class Hit {
        private Long noteId;
        private String noteTitle;
        private String text;
        private double score;
    }
}
