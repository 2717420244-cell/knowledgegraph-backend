package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

/**
 * 掌握度按主题聚合的一行。
 *
 * <p>「薄弱」平铺成概念清单只能告诉你哪几个点不会；按主题聚起来才能回答
 * 「我这一整块知识是不是都没吃透」——这是聚簇接口存在的第二个理由。
 */
@Data
public class ReviewTopicStat {

    /** 主题 id，-1 = 未归类（孤立概念） */
    private int topicId;

    /** 主题名（簇内度最高的概念） */
    private String topicName;

    /** 主题内概念总数 */
    private int size;

    /** 至少测过一次的概念数 */
    private int tested;

    private int mastered;

    private int shaky;

    private int weak;

    private int probing;

    /** 主题内正确率 0~1；没测过为 0 */
    private double rate;
}
