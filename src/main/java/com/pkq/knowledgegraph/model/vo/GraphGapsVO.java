package com.pkq.knowledgegraph.model.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 知识缺口（断层诊断）结果。
 *
 * <p>四类缺口都是**结构上的确定性事实**，不经过大模型：
 * <ol>
 *   <li>{@code isolated}：一条关系都没有，完全孤立；</li>
 *   <li>{@code leafCount}：只连了一条关系的「单线概念」——树上叶子的正常形态，作为中性信息，不算告警；</li>
 *   <li>{@code underlinked}：被多篇笔记提到、却几乎没连起来——「说过很多次，但从没和别的东西连上」；</li>
 *   <li>{@code cutPoints}：割点，去掉它图会裂成几块，这类概念是单点风险；</li>
 *   <li>{@code smallComponents}：很小的连通块，说明这块知识还没接进主图。</li>
 * </ol>
 *
 * <p>每类除了明细还带一个 total：明细按需截断（默认 20 条），
 * 但「一共多少个」必须是真的，否则卡片上的数字会骗人。
 */
@Data
public class GraphGapsVO {

    /** 实体总数 */
    private int nodeCount;
    /** 实体间关系总数（不含 Document -[:CONTAINS]-> 实体） */
    private int edgeCount;

    private List<IsolatedNode> isolated;
    private int isolatedTotal;
    /** 只连了一条关系的概念数量（叶子），中性指标，不进告警列表 */
    private int leafCount;

    private List<UnderlinkedNode> underlinked;
    private int underlinkedTotal;

    private List<CutPoint> cutPoints;
    private int cutPointTotal;
    /** 割点里度数 ≥ 5 的「枢纽级」数量：真正值得关注的那批 */
    private int cutPointHubTotal;

    private List<Component> smallComponents;
    private int smallComponentTotal;

    /** 完全孤立的概念：度数为 0。 */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class IsolatedNode {
        private String name;
        /** 度数（关系条数） */
        private int degree;
    }

    /** 被反复提到却几乎没连：笔记篇数多、度数小。 */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class UnderlinkedNode {
        private String name;
        /** 有多少篇笔记提到过它（Document -[:CONTAINS]-> 它） */
        private int docCount;
        private int degree;
    }

    /** 割点：删掉它之后，图会被切成 parts 块。 */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class CutPoint {
        private String name;
        private int degree;
        /** 移除该点后连通的块数（>= 2 才算割点） */
        private int parts;
    }

    /** 一个小的连通分量。 */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Component {
        private int size;
        /** 最多列 5 个名字，够用户认出来是哪一块 */
        private List<String> names;
    }
}
