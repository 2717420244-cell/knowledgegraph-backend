package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphGapsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 断层诊断：从图的形状里算出「缺什么」。
 *
 * <p>为什么这件事必须由图来做：用户问「我还缺什么」，需要的是**全集上的结构运算**
 * （连通分量、割点、度分布），而不是一次文本检索。把 48 篇笔记全贴给大模型，
 * 它能帮你总结，但没法可靠地回答「哪 7 个概念只被一个节点连着」——这类问题的答案
 * 是拓扑性质，不是语义相似度。
 *
 * <p>四类缺口的口径见 {@link GraphGapsVO}。所有计算都是 O(V+E) 或 V×(V+E)，
 * 459 节点 / 589 边在毫秒级，不做缓存（数据一变就该立刻反映，缓存反而制造不一致）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphGapService {

    /** 明细最多返回多少条；卡片上只显示前 5 条，多的留给「展开」 */
    static final int MAX_ITEMS = 20;

    /** 小于这个规模的连通块算「知识碎片」 */
    static final int SMALL_COMPONENT_SIZE = 5;

    /** 割点里度数达到这个值的算「枢纽级」——树状图里割点很多，枢纽才值得看 */
    static final int HUB_CUT_DEGREE = 5;

    private final Neo4jGraphService neo4jGraphService;

    public GraphGapsVO gaps(Long ownerId) {
        return analyze(neo4jGraphService.loadTopology(ownerId), MAX_ITEMS);
    }

    /**
     * 纯函数版本：给定拓扑算出四类缺口。单测直接喂合成图，不需要 Neo4j。
     *
     * @param topology 裸拓扑
     * @param maxItems 每类明细最多返回几条
     */
    public static GraphGapsVO analyze(GraphTopology topology, int maxItems) {
        GraphGapsVO result = new GraphGapsVO();
        List<String> nodes = topology == null || topology.nodes() == null ? List.of() : topology.nodes();
        List<GraphTopology.Edge> edges = topology == null || topology.edges() == null ? List.of() : topology.edges();
        Map<String, Integer> docCounts = topology == null || topology.docCounts() == null
                ? Map.of() : topology.docCounts();

        result.setNodeCount(nodes.size());
        result.setEdgeCount(edges.size());
        if (nodes.isEmpty()) {
            result.setIsolated(List.of());
            result.setUnderlinked(List.of());
            result.setCutPoints(List.of());
            result.setSmallComponents(List.of());
            return result;
        }

        Map<String, Integer> index = new HashMap<>();
        for (String name : nodes) {
            index.putIfAbsent(name, index.size());
        }
        int n = index.size();

        // 邻接表用 Set：MERGE 保证同一 (a, 类型, b) 只有一条，但 a-b 之间可能有多条不同类型，
        // 结构分析（连通性/割点）只关心「有没有连」，重复边会把度数与割点判断都搞乱。
        List<Set<Integer>> adjacency = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            adjacency.add(new LinkedHashSet<>());
        }
        for (GraphTopology.Edge edge : edges) {
            Integer a = index.get(edge.source());
            Integer b = index.get(edge.target());
            if (a == null || b == null || a.equals(b)) {
                continue;
            }
            adjacency.get(a).add(b);
            adjacency.get(b).add(a);
        }

        String[] names = new String[n];
        for (Map.Entry<String, Integer> e : index.entrySet()) {
            names[e.getValue()] = e.getKey();
        }

        fillIsolated(result, adjacency, names, maxItems);
        fillUnderlinked(result, adjacency, names, docCounts, maxItems);
        fillComponents(result, adjacency, names, maxItems);
        fillCutPoints(result, adjacency, names, maxItems);
        return result;
    }

    /**
     * 完全孤立的概念：一条关系都没有。
     *
     * <p>早期版本把「度 ≤ 1」都算作悬空，实测在 48 篇演示数据上得到 257 个
     * （253 个度 1 + 4 个度 0），面板头条读起来像图谱烂掉了——但
     * 稀疏的树状图里 55% 的概念只连一条边是正常形态（Faiss、BM25 这类
     * 具体工具本来就只在一处出现）。所以这里只报真正孤立（度 0），
     * 度 1 的单线概念改用 {@code leafCount} 作中性信息。
     */
    private static void fillIsolated(GraphGapsVO result, List<Set<Integer>> adjacency,
                                     String[] names, int maxItems) {
        List<GraphGapsVO.IsolatedNode> all = new ArrayList<>();
        int leaves = 0;
        for (int i = 0; i < adjacency.size(); i++) {
            int degree = adjacency.get(i).size();
            if (degree == 0) {
                all.add(new GraphGapsVO.IsolatedNode(names[i], degree));
            } else if (degree == 1) {
                leaves++;
            }
        }
        all.sort(Comparator.comparing(GraphGapsVO.IsolatedNode::getName));
        result.setIsolatedTotal(all.size());
        result.setLeafCount(leaves);
        result.setIsolated(limit(all, maxItems));
    }

    /**
     * 被反复提到却几乎没连起来：笔记篇数 ≥ 2、连接数 ≤ 2。
     *
     * <p>这类是四类里最有「建议价值」的：一篇笔记里反复出现的概念，
     * 如果只连了一两条边，通常意味着抽取时没抽出它和其他概念的关系。
     */
    private static void fillUnderlinked(GraphGapsVO result, List<Set<Integer>> adjacency,
                                        String[] names, Map<String, Integer> docCounts, int maxItems) {
        List<GraphGapsVO.UnderlinkedNode> all = new ArrayList<>();
        for (int i = 0; i < adjacency.size(); i++) {
            int degree = adjacency.get(i).size();
            int docs = docCounts.getOrDefault(names[i], 0);
            if (docs >= 2 && degree <= 2) {
                all.add(new GraphGapsVO.UnderlinkedNode(names[i], docs, degree));
            }
        }
        all.sort(Comparator.comparingInt(GraphGapsVO.UnderlinkedNode::getDocCount).reversed()
                .thenComparingInt(GraphGapsVO.UnderlinkedNode::getDegree)
                .thenComparing(GraphGapsVO.UnderlinkedNode::getName));
        result.setUnderlinkedTotal(all.size());
        result.setUnderlinked(limit(all, maxItems));
    }

    /** 小连通块（2—4 个节点）。size=1 的已经算在「悬空概念」里，不重复计。 */
    private static void fillComponents(GraphGapsVO result, List<Set<Integer>> adjacency,
                                       String[] names, int maxItems) {
        int n = adjacency.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < n; i++) {
            for (int j : adjacency.get(i)) {
                union(parent, i, j);
            }
        }
        Map<Integer, List<String>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(names[i]);
        }
        List<GraphGapsVO.Component> small = new ArrayList<>();
        for (List<String> group : groups.values()) {
            if (group.size() >= 2 && group.size() < SMALL_COMPONENT_SIZE) {
                List<String> sample = group.size() <= 5 ? List.copyOf(group) : List.copyOf(group.subList(0, 5));
                small.add(new GraphGapsVO.Component(group.size(), sample));
            }
        }
        small.sort(Comparator.comparingInt(GraphGapsVO.Component::getSize));
        result.setSmallComponentTotal(small.size());
        result.setSmallComponents(limit(small, maxItems));
    }

    /**
     * 割点：删掉它，它所在的那一块会被切成 pieces 块（pieces ≥ 2）。
     *
     * <p>先用 Tarjan 找出候选，再对每个候选算「它的邻居被分成几块」——
     * 这个数字直接回答「去掉它，有几个概念会和它原来那一片失去联系」，
     * 比单纯说「它是割点」对用户有用得多。
     *
     * <p>注意不能简单数「删点后全图有几个连通块」：图里本来就有 G 这种孤立点
     * 和 H-I 这种小碎片，那样算出来会把它们都算进 parts，数字虚高。
     */
    private static void fillCutPoints(GraphGapsVO result, List<Set<Integer>> adjacency,
                                      String[] names, int maxItems) {
        List<GraphGapsVO.CutPoint> all = new ArrayList<>();
        int hubs = 0;
        for (int v : articulationPoints(adjacency)) {
            int pieces = piecesAfterRemoval(adjacency, v);
            if (pieces >= 2) {
                int degree = adjacency.get(v).size();
                if (degree >= HUB_CUT_DEGREE) {
                    hubs++;
                }
                all.add(new GraphGapsVO.CutPoint(names[v], degree, pieces));
            }
        }
        // parts 降序 → 度降序 → 名字；分组反了会让「断成 3 块的」排到 2 块的后面
        all.sort(Comparator.comparingInt(GraphGapsVO.CutPoint::getParts).reversed()
                .thenComparing(Comparator.comparingInt(GraphGapsVO.CutPoint::getDegree).reversed())
                .thenComparing(GraphGapsVO.CutPoint::getName));
        result.setCutPointTotal(all.size());
        result.setCutPointHubTotal(hubs);
        result.setCutPoints(limit(all, maxItems));
    }

    /** Tarjan 割点（无向图，邻接用 Set 去重）。 */
    static List<Integer> articulationPoints(List<Set<Integer>> adjacency) {
        int n = adjacency.size();
        int[] disc = new int[n];
        int[] low = new int[n];
        boolean[] visited = new boolean[n];
        boolean[] isCut = new boolean[n];
        int[] time = {0};
        for (int i = 0; i < n; i++) {
            if (!visited[i]) {
                dfsCut(i, -1, adjacency, disc, low, visited, isCut, time);
            }
        }
        List<Integer> cut = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (isCut[i]) {
                cut.add(i);
            }
        }
        return cut;
    }

    private static void dfsCut(int u, int parent, List<Set<Integer>> adjacency,
                               int[] disc, int[] low, boolean[] visited, boolean[] isCut, int[] time) {
        visited[u] = true;
        disc[u] = low[u] = ++time[0];
        int children = 0;
        for (int v : adjacency.get(u)) {
            if (v == parent) {
                continue;
            }
            if (!visited[v]) {
                children++;
                dfsCut(v, u, adjacency, disc, low, visited, isCut, time);
                low[u] = Math.min(low[u], low[v]);
                boolean rootWithTwoSubtrees = parent == -1 && children > 1;
                boolean nonRootWithSeparatingChild = parent != -1 && low[v] >= disc[u];
                if (rootWithTwoSubtrees || nonRootWithSeparatingChild) {
                    isCut[u] = true;
                }
            } else {
                low[u] = Math.min(low[u], disc[v]);
            }
        }
    }

    /**
     * 去掉 removed 之后，**它的邻居**被分到几个连通块里。
     *
     * <p>只遍历邻居可达的部分，不碰图里本来就断开的其他分量——这样 parts 才等于
     * 「这个点带来的分裂数」，而不是「全图有几个块」。
     */
    static int piecesAfterRemoval(List<Set<Integer>> adjacency, int removed) {
        int n = adjacency.size();
        boolean[] visited = new boolean[n];
        visited[removed] = true;
        int pieces = 0;
        Deque<Integer> stack = new ArrayDeque<>();
        for (int start : adjacency.get(removed)) {
            if (visited[start]) {
                continue;
            }
            pieces++;
            visited[start] = true;
            stack.push(start);
            while (!stack.isEmpty()) {
                int cur = stack.pop();
                for (int v : adjacency.get(cur)) {
                    if (!visited[v]) {
                        visited[v] = true;
                        stack.push(v);
                    }
                }
            }
        }
        return pieces;
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) {
            parent[rb] = ra;
        }
    }

    private static <T> List<T> limit(List<T> list, int maxItems) {
        int cap = Math.max(0, maxItems);
        return list.size() <= cap ? new ArrayList<>(list) : new ArrayList<>(list.subList(0, cap));
    }

    /** 供单测/日志用：把分母聚起来，避免调用方各算一遍。 */
    public static Set<String> allNames(GraphTopology topology) {
        return new HashSet<>(topology == null || topology.nodes() == null ? List.of() : topology.nodes());
    }
}
