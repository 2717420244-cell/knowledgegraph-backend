package com.pkq.knowledgegraph.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * 一轮复习的题目集合。
 *
 * <p>带上 {@code poolSize} / {@code verifiedSize} 是刻意的：
 * 题库为空时界面要能说清「是图谱没内容」还是「有内容但都没通过出处核验」，
 * 而不是给用户一句「暂无题目」。
 */
@Data
@AllArgsConstructor
public class ReviewSessionVO {

    private List<ReviewQuestionVO> questions;

    /** 通过结构闸门（L1）的关系数 */
    private int poolSize;

    /** 再通过出处核验（L3）的关系数 */
    private int verifiedSize;

    /** 为空表示正常；否则说明这次为什么题少／没题 */
    private String hint;
}
