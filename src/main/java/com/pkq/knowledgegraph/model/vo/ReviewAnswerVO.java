package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 一道题的判分结果 + 依据。
 *
 * <p>答案不是「模型说的」，而是图谱里那条边：{@code noteIds} 指向抽出这条关系的笔记，
 * 用户可以从「你答错了」一路点到原文。这是这套出题方式区别于模型自问自答的地方。
 */
@Data
public class ReviewAnswerVO {

    private boolean correct;

    private String correctKey;

    private String correctText;

    /** 讲清为什么：答错时给出正确关系，方向题答反时明确说「方向反了」 */
    private String explain;

    /** 这条关系出自哪几篇笔记（可点进阅读页核对） */
    private List<Long> noteIds;

    /** 方向题是否答成了反向，前端据此显示不同的提示 */
    private boolean directionReversed;
}
