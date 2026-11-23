package com.pkq.knowledgegraph.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识图谱里的一条完整链路，例如：
 * <pre>RAG -[DEPENDS_ON]-> 向量检索 -[RELATED_TO]-> Embedding</pre>
 *
 * <p>与 {@link RelationPath} 的区别：RelationPath 是拍平后的单条边，只知道"谁连了谁"；
 * 一条链路保留了「从哪个概念出发、经过哪些概念、最终到哪个概念」的顺序信息，
 * 模型据此才能理解"A 通过 B 影响 C"这类推导，而不是拿到一堆互不相干的边。
 */
@Data
public class GraphPath {

    /** 链路经过的节点名，按顺序（首节点为命中实体） */
    private List<String> nodes = new ArrayList<>();

    /** 链路经过的边，按顺序 */
    private List<RelationPath> edges = new ArrayList<>();

    /** 展示/拼 Prompt 用的文本 */
    private String text;

    public static GraphPath of(List<RelationPath> edges) {
        GraphPath path = new GraphPath();
        path.setEdges(edges);

        List<String> nodes = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < edges.size(); i++) {
            RelationPath edge = edges.get(i);
            if (i == 0) {
                nodes.add(edge.getSource());
                sb.append(edge.getSource());
            }
            nodes.add(edge.getTarget());
            // F-08 修复：朝向以 edge.forward 为准。无向匹配出来的路径里，边可能是反向走到的，
            // 一律写成 "->" 会拼出图谱中并不存在的关系（如 Harness -[DEPENDS_ON]-> 大语言模型）。
            sb.append(edge.isForward() ? " -[" : " <-[")
                    .append(edge.getRelation())
                    .append(edge.isForward() ? "]-> " : "]- ")
                    .append(edge.getTarget());
        }
        path.setNodes(nodes);
        path.setText(sb.toString());
        return path;
    }
}
