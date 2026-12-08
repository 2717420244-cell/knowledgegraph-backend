package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 掌握度地图：把「你哪里真的没掌握」量化成一张分布图。
 *
 * <p>这是整个复习功能的主产出物——不是分数，是「薄弱在哪」。
 * 分数只能告诉你考得差，分布才能告诉你接下来该看哪几个概念。
 */
@Data
public class ReviewMasteryVO {

    /** 图谱里的概念总数（分母） */
    private int conceptCount;

    /** 至少测过一次的概念数 */
    private int testedCount;

    private int untestedCount;

    private int totalAnswers;

    private int correctAnswers;

    /** 总体正确率 0~1 */
    private double correctRate;

    private int masteredCount;

    private int shakyCount;

    private int weakCount;

    private int probingCount;

    /** 薄弱概念（正确率升序），最多 10 个 */
    private List<ReviewConceptStat> weakConcepts;

    /**
     * 全部已测概念（正确率升序，不截断）。
     *
     * <p>图谱页要「按掌握度着色」，就必须知道每个测过的概念落在哪一档——
     * 只给 weakConcepts 的话，掌握了的节点没法标绿，等于图上一半信息是缺的。
     * 未测概念不在这里，由前端当「灰」处理（数量 = conceptCount - testedCount）。
     */
    private List<ReviewConceptStat> testedConcepts;

    /** 未测过的概念（按图谱度数无关，随机取若干），最多 10 个 */
    private List<String> untestedConcepts;

    /**
     * 掌握度按主题分组（来自 {@link GraphTopicAlgorithm} 的标签传播聚簇）。
     * 排序：先「有薄弱/凑合概念的主题」（最该补的在前），再按 size 降序；未归类排最后。
     */
    private List<ReviewTopicStat> topicStats;
}
