package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

/**
 * 一个概念的掌握度。
 *
 * <p>{@code level} 五档：WEAK（薄弱）/ SHAKY（待巩固）/ MASTERED（掌握）/
 * PROBING（测过一次，样本不足）/ 未测的概念不出现在这个列表里。
 * 低于 2 次样本不给「掌握」判定——一道 4 选 1 蒙对就记成掌握，比不测更误导。
 */
@Data
public class ReviewConceptStat {

    private String name;

    private int total;

    private int correct;

    private double rate;

    /** WEAK / SHAKY / MASTERED / PROBING */
    private String level;

    private String lastAt;
}
