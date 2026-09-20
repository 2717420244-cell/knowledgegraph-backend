package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 节点详情：给前端右侧抽屉用。
 */
@Data
public class GraphNodeDetailVO {

    private String id;
    private String label;
    private String name;
    private String description;

    /** 从这个知识点出发的关系 */
    private List<Neighbor> neighbors = new ArrayList<>();

    /** 这个知识点出自哪些笔记 */
    private List<SourceNote> sourceNotes = new ArrayList<>();

    @Data
    public static class Neighbor {
        /** 关系类型 */
        private String relation;
        /** true = 从本节点指向对方；false = 对方指向本节点 */
        private boolean outgoing;
        private String otherName;
        private String otherLabel;
    }

    @Data
    public static class SourceNote {
        private Long noteId;
        private String title;
    }
}