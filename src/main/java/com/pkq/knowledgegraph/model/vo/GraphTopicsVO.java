package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识主题（社区发现结果）。
 *
 * <p>为什么要这一层：现在系统是「笔记 → 概念 → 关系」直接铺开，459 个概念平铺在图上，
 * 中间没有「主题」这一层。用户打开图谱看到一片糊，掌握度也只能给一个 459 概念的大盘。
 * 聚簇补的就是这层中间结构：概念先归属主题，主题再归属整个知识库。
 *
 * <p>簇名用「簇内度数最高的概念」而不是让大模型起名：确定性、零成本、可复现，
 * 而且被问「主题名哪来的」一句话就能答清。
 */
@Data
public class GraphTopicsVO {

    /** 参与聚簇的概念数 */
    private int nodeCount;

    /** 参与聚簇的关系数（不含 CONTAINS） */
    private int edgeCount;

    /** 主题数（不含「未归类」） */
    private int clusterCount;

    /** 最大主题的规模 */
    private int largestClusterSize;

    /** 最大主题占比，用来判断「聚簇是否失败」（>0.6 说明几乎没分开） */
    private double largestClusterShare;

    /** 跨主题的桥概念总数（去重） */
    private int bridgeCount;

    /** 只连一条线的概念数（中性指标，说明这张图本来就稀疏） */
    private int leafCount;

    /** 按规模降序的主题列表；「未归类」（id=-1）排最后 */
    private List<Topic> topics = new ArrayList<>();

    /** 全局桥概念：按其跨主题边数降序，最多 10 个 */
    private List<TopicBridge> bridges = new ArrayList<>();

    /** 概念名 → 主题 id 的完整映射（前端图谱着色用；-1 = 未归类） */
    private Map<String, Integer> assignments = new LinkedHashMap<>();

    @Data
    public static class Topic {

        /** 簇编号，0 是最大簇；-1 是未归类 */
        private int id;

        /** 簇名 = 簇内度数最高的概念 */
        private String name;

        private int size;

        /** 簇内边数（只算两端都在簇内） */
        private int edgeCount;

        /** 簇内单线概念数（簇内度 1），是「这个主题内部还没串起来」的信号 */
        private int leafCount;

        /** 簇内度数最高的前 N 个概念 */
        private List<Concept> topConcepts = new ArrayList<>();

        /** 这个簇连向其他簇的桥概念 */
        private List<TopicBridge> bridges = new ArrayList<>();

        /** 支撑这个主题的笔记数（去重；一篇笔记会同时支撑多个主题） */
        private int noteCount;

        /** 支撑这个主题的笔记（按贡献概念数降序，最多 5 篇） */
        private List<NoteRef> notes = new ArrayList<>();
    }

    /** 主题 → 笔记的落点：让「主题」也能回得到原文 */
    @Data
    public static class NoteRef {

        private Long id;

        private String title;

        /** 这篇笔记为当前主题贡献了几个概念 */
        private int concepts;

        public static NoteRef of(Long id, String title, int concepts) {
            NoteRef ref = new NoteRef();
            ref.setId(id);
            ref.setTitle(title);
            ref.setConcepts(concepts);
            return ref;
        }
    }

    @Data
    public static class Concept {

        private String name;

        /** 簇内度数（只算簇内邻居），用于排序与命名 */
        private int degree;

        private int docs;

        public static Concept of(String name, int degree, int docs) {
            Concept concept = new Concept();
            concept.setName(name);
            concept.setDegree(degree);
            concept.setDocs(docs);
            return concept;
        }
    }

    @Data
    public static class TopicBridge {

        private String concept;

        /** 目标主题编号 */
        private int targetId;

        /** 目标主题名 */
        private String targetName;

        /** 这个概念连向该主题的边数 */
        private int edges;

        public static TopicBridge of(String concept, int targetId, String targetName, int edges) {
            TopicBridge bridge = new TopicBridge();
            bridge.setConcept(concept);
            bridge.setTargetId(targetId);
            bridge.setTargetName(targetName);
            bridge.setEdges(edges);
            return bridge;
        }
    }
}
