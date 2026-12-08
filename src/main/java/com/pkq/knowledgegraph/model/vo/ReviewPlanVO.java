package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 复习计划：把「测过什么、还差什么、下一步练什么」合成一张卡片。
 *
 * <p>刻意只返回「聚合结论 + 一个建议句」，不返回题目本身——
 * 计划页只负责告诉用户方向，出题仍走 /api/review/session（带 focus）。
 * 这样「看计划」不消耗去重配额，也不会因为刷新计划就把当天的题用光。
 */
@Data
public class ReviewPlanVO {

    /** 图里的概念总数 */
    private int conceptCount;

    /** 测过（至少一次）的概念数 */
    private int testedCount;

    /** 是否有任何答题记录；false 时前端应引导「先做一组」而不是展示空队列 */
    private boolean hasRecord;

    private int totalAnswers;

    private int correctAnswers;

    private double correctRate;

    /** 非掌握（薄弱 + 待巩固 + 样本不足）的概念数 */
    private int weakCount;

    /** 待巩固队列，按正确率升序，最多 5 个 */
    private List<ReviewConceptStat> queue;

    /** 规则生成的下一步建议（不调用大模型，保证可复现、可解释） */
    private String suggestion;
}
