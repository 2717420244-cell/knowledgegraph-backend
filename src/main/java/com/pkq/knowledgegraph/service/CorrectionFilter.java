package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.dto.GraphEdge;
import com.pkq.knowledgegraph.model.dto.GraphNode;
import com.pkq.knowledgegraph.model.entity.GraphCorrection;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用人工纠错登记过滤大模型的抽取结果（缺陷 F-10 的修复核心）。
 *
 * <p>纯静态函数：不碰 MySQL、不碰 Neo4j，合成数据可单测。
 * 语义 =「用户表达过的意图优先于模型输出」：
 * <ul>
 *   <li>先做合并重定向（含链式 a→b、b→c 解析成 a→c），再做删除过滤 ——
 *       顺序不能反：用户把「RAG技术」合并进「RAG」后又删过「RAG -[x]-> Y」，
 *       重解析抽出的「RAG技术 -[x]-> Y」必须先改名成「RAG」才能命中删除记录。</li>
 *   <li>边删除记录按「重定向后的三要素」精确匹配（source+relation+target）。</li>
 *   <li>重定向把一条边两端并成同一个点时，这条自环是合并的副产品不是知识，丢弃。</li>
 *   <li>不改入参对象：返回新的 ExtractionResult，节点按重定向后的名字去重。</li>
 * </ul>
 *
 * <p>为什么不用 Neo4j 节点属性（deleted:true / mergedInto）而用 MySQL 登记表：
 * 被删的节点会被 DETACH DELETE 物理清掉，属性没地方挂；而登记表天然按用户隔离、
 * 可列出、可撤销，重解析时一次 selectList 就拿到全部意图，不用逐节点查标记。
 */
public final class CorrectionFilter {

    /** 合并链解析封顶：正常不可能有这么深的链，防纠错记录成环（a→b、b→a）时死循环 */
    static final int MAX_CHAIN_DEPTH = 64;

    private CorrectionFilter() {
    }

    public static ExtractionResult apply(List<GraphCorrection> corrections, ExtractionResult result) {
        if (result == null) {
            return null;
        }
        ExtractionResult out = new ExtractionResult();
        if (corrections == null || corrections.isEmpty()) {
            if (result.getNodes() != null) {
                out.getNodes().addAll(result.getNodes());
            }
            if (result.getEdges() != null) {
                out.getEdges().addAll(result.getEdges());
            }
            return out;
        }

        // 1. 把登记拆成三张查找表
        Map<String, String> mergeMap = new HashMap<>();
        Set<String> deletedNodes = new HashSet<>();
        Set<String> deletedEdges = new HashSet<>();
        for (GraphCorrection c : corrections) {
            if (c == null || c.getKind() == null) {
                continue;
            }
            switch (c.getKind()) {
                case GraphCorrection.KIND_NODE_MERGE -> {
                    if (c.getSource() != null && c.getMergedInto() != null
                            && !c.getSource().equals(c.getMergedInto())) {
                        mergeMap.put(c.getSource(), c.getMergedInto());
                    }
                }
                case GraphCorrection.KIND_NODE_DELETE -> {
                    if (c.getSource() != null) {
                        deletedNodes.add(c.getSource());
                    }
                }
                case GraphCorrection.KIND_EDGE_DELETE -> {
                    if (c.getSource() != null && c.getRelation() != null && c.getTarget() != null) {
                        deletedEdges.add(edgeKey(c.getSource(), c.getRelation(), c.getTarget()));
                    }
                }
                default -> {
                    // 未知 kind 忽略：以后新增纠错类型时，旧版过滤器只是不拦截，不会崩
                }
            }
        }

        // 2. 合并链解析：每个 from 一路跟到最终目标
        Map<String, String> resolved = new HashMap<>();
        for (String from : mergeMap.keySet()) {
            resolved.put(from, resolveChain(from, mergeMap));
        }

        // 3. 节点：重定向 → 剔除已删 → 按最终名去重（description 以先到者为准）
        Set<String> keptNames = new HashSet<>();
        if (result.getNodes() != null) {
            for (GraphNode node : result.getNodes()) {
                if (node == null || node.getName() == null || node.getName().isBlank()) {
                    continue;
                }
                String name = resolved.getOrDefault(node.getName(), node.getName());
                if (deletedNodes.contains(name) || !keptNames.add(name)) {
                    continue;
                }
                GraphNode copy = new GraphNode();
                copy.setName(name);
                copy.setType(node.getType());
                copy.setDescription(node.getDescription());
                out.getNodes().add(copy);
            }
        }

        // 4. 边：两端重定向 → 剔除（重定向产生的自环 / 端点已删 / 三要素已删 / 撞出的重复边）
        if (result.getEdges() != null) {
            Set<String> seen = new HashSet<>();
            for (GraphEdge edge : result.getEdges()) {
                if (edge == null || edge.getSource() == null || edge.getTarget() == null
                        || edge.getRelation() == null) {
                    continue;
                }
                String s = resolved.getOrDefault(edge.getSource(), edge.getSource());
                String t = resolved.getOrDefault(edge.getTarget(), edge.getTarget());
                boolean redirected = !s.equals(edge.getSource()) || !t.equals(edge.getTarget());
                if (redirected && s.equals(t)) {
                    continue;
                }
                if (deletedNodes.contains(s) || deletedNodes.contains(t)) {
                    continue;
                }
                String key = edgeKey(s, edge.getRelation(), t);
                if (deletedEdges.contains(key) || !seen.add(key)) {
                    continue;
                }
                GraphEdge copy = new GraphEdge();
                copy.setSource(s);
                copy.setTarget(t);
                copy.setRelation(edge.getRelation());
                out.getEdges().add(copy);
            }
        }
        return out;
    }

    private static String resolveChain(String from, Map<String, String> mergeMap) {
        String cur = from;
        for (int i = 0; i < MAX_CHAIN_DEPTH; i++) {
            String next = mergeMap.get(cur);
            if (next == null || next.equals(cur)) {
                return cur;
            }
            cur = next;
        }
        // 链深超限（几乎必是记录成环）：停在当前位置而不是抛异常 ——
        // 过滤是尽力而为的兜底，不该让整篇笔记解析失败
        return cur;
    }

    private static String edgeKey(String source, String relation, String target) {
        return source + "\u0001" + relation + "\u0001" + target;
    }
}
