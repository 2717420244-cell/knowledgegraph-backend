package com.pkq.knowledgegraph.model.vo;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 知识图谱中的一条关系路径，用于组装上下文。
 *
 * <p>{@code source}/{@code target} 表示**路径的遍历顺序**（从链路上一跳走到下一跳），
 * 不一定等于这条边在库里的存储方向；{@code forward} 为 {@code false} 时表示这条边是
 * 反向遍历到的，库里存的是 {@code target -> source}。
 *
 * <p>早期实现把「存储方向」直接当成「链路走向」，无向匹配出来的两跳路径因此会拼出
 * 图谱中并不存在的边（缺陷 F-08），故补上朝向标记。
 */
@Data
@NoArgsConstructor
public class RelationPath {

    /** 路径上的当前节点 */
    private String source;

    private String relation;

    /** 路径上的下一个节点（遍历方向），不一定是库里这条边的终点 */
    private String target;

    /** true = 库里就是 source -> target；false = 库里是 target -> source（反向遍历） */
    private boolean forward = true;

    public RelationPath(String source, String relation, String target) {
        this(source, relation, target, true);
    }

    public RelationPath(String source, String relation, String target, boolean forward) {
        this.source = source;
        this.relation = relation;
        this.target = target;
        this.forward = forward;
    }

    /** 前端展示用，始终按**存储方向**输出："RAG -[DEPENDS_ON]-> 向量检索" */
    public String toText() {
        return forward
                ? source + " -[" + relation + "]-> " + target
                : target + " -[" + relation + "]-> " + source;
    }
}
