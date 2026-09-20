package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 图谱统计，首页仪表盘用。
 */
@Data
public class GraphStatsVO {

    private long nodeCount;

    private long relationCount;

    /** 按标签统计，前端拿它做图例 */
    private List<LabelCount> labelStats;

    /** 按关系类型统计，前端拿它给连线配色 */
    private List<RelationCount> relationStats;

    @Data
    public static class LabelCount {
        private String label;
        private long count;
    }

    @Data
    public static class RelationCount {
        private String relation;
        private long count;
    }
}