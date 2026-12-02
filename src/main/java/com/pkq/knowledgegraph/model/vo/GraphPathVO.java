package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.List;

/**
 * 学习路径：以目标概念为终点、沿 DEPENDS_ON 反向可达的「前置知识」清单。
 *
 * <p>排序不是随便排的：先 Tarjan 找强连通分量缩点，再对缩点后的 DAG 做拓扑排序 ——
 * 保证每个概念排在它所有前置概念之后。抽取出的依赖关系可能有环
 * （A 依赖 B、B 又依赖 A），环内概念没有先后之分，缩成一个点后整体给同一层级，
 * 前端提示「这几个互相依赖，先后无所谓」。
 *
 * <p>全程只用图结构，不调用大模型 —— 路径的每一步都能在图谱里回查到那条边。
 */
@Data
public class GraphPathVO {

    /** 目标概念（路径的终点：学完它，路径才算走完） */
    private String target;

    /** 沿 DEPENDS_ON 反向可达的前置概念总数（不含目标自己） */
    private int prerequisiteCount;

    /** 依赖子图里的边数（用于前端显示路径密度） */
    private int edgeCount;

    /** 环的概念数（0 = 依赖图无环，路径是严格全序） */
    private int cyclicCount;

    /** 按学习顺序排列的步骤（不含目标自己，目标永远是最后一个学） */
    private List<Step> steps;

    /** 环成员概念（互相依赖、先后无所谓；为空表示无环） */
    private List<Cycle> cycles;

    @Data
    public static class Step {
        /** 概念名 */
        private String name;

        /** 建议学习层级（0 = 没有任何前置，可以最先学；同层可并行） */
        private int level;

        /** 它直接依赖谁（即「学它之前要先学」的下一层概念） */
        private List<String> dependsOn;

        /** 谁直接依赖它（子图范围内） */
        private List<String> requiredBy;

        /** 它出自几篇笔记（与主题页口径一致，帮用户找阅读材料） */
        private int docs;

        public static Step of(String name, int level, List<String> dependsOn,
                              List<String> requiredBy, int docs) {
            Step s = new Step();
            s.name = name;
            s.level = level;
            s.dependsOn = dependsOn;
            s.requiredBy = requiredBy;
            s.docs = docs;
            return s;
        }
    }

    @Data
    public static class Cycle {
        /** 环内概念（互相依赖可达，先后无所谓；按字典序排，不承诺成简单环） */
        private List<String> members;

        public static Cycle of(List<String> members) {
            Cycle c = new Cycle();
            c.members = members;
            return c;
        }
    }
}
