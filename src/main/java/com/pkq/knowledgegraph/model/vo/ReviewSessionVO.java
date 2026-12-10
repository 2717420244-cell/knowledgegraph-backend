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
 *
 * <p>{@code focus} / {@code focusFallback} 回显「这次到底考的是不是我要的那个概念」：
 * 聚焦失败时系统会放宽范围，但必须说出来，不能让用户以为考的还是他点的那个。
 */
@Data
@AllArgsConstructor
public class ReviewSessionVO {

    private List<ReviewQuestionVO> questions;

    /** 通过结构闸门（L1）的关系数（聚焦时是聚焦范围内的数量） */
    private int poolSize;

    /** 再通过出处核验（L3）的关系数 */
    private int verifiedSize;

    /** 为空表示正常；否则说明这次为什么题少／没题 */
    private String hint;

    /** 本次聚焦的概念；为空表示随机出题 */
    private String focus;

    /** true 表示聚焦失败、已放宽到全库（hint 里会写明） */
    private boolean focusFallback;

    /** 严格单概念复习时回显的那个概念（题面与答案都落在它身上） */
    private String concept;

    /** true 表示严格模式：题量由素材决定，不足也不换成别的概念 */
    private boolean strict;
}
