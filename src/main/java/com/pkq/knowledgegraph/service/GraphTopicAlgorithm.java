package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 标签传播聚簇的纯函数实现。给定拓扑算出主题，单测直接喂合成图，不需要 Neo4j。
 *
 * <p>算法（Raghavan et al. 2007, Label Propagation）：每个节点先给自己一个唯一标签，
 * 然后反复扫描，每个节点把标签改成邻居中出现次数最多的那个，直到没有节点再改为止。
 * 收敛后的「同标签节点集合」就是一个主题。
 *
 * <p>确定性保证（这是敢把它当接口用的前提）：
 * <ul>
 *   <li>扫描顺序固定（按节点在拓扑里的顺序）；</li>
 *   <li>标签平局时取数值最小的标签；</li>
 *   <li>最大迭代次数封顶（{@link #MAX_ITERATIONS}），防震荡保险。</li>
 * </ul>
 * 同一份图，两次调用产出一模一样的簇划分与编号（编号规则：规模降序，同规模按首元素字典序）。
 *
 * <p>口径与 {@code GraphGapService} 一致：邻接用 Set 去重（a-b 之间可能有多条不同类型的边，
 * 聚簇只关心「有没有连」）；孤立节点（度 0）不参与聚簇，归入「未归类」（id=-1）。
 */
public final class GraphTopicAlgorithm {

    /** 最大迭代轮数。标签传播实践中几轮就收敛，封顶只是防震荡保险 */
    static final int MAX_ITERATIONS = 30;

    /**
     * 主题最小规模：LPA 收敛后小于这个数的簇会被并入联系最紧的邻居簇。
     *
     * <p>为什么必须有这一步：标签传播在稀疏图上会把长尾概念切成一堆三五个点的小簇
     * （459 个概念的真图能切出 45 簇，其中大半 size<10），前端主题页没法看，
     * 掌握度按主题分组也会碎成渣。合并规则是确定性的（见 {@link #mergeSmall}），
     * 所以「两次调用结果一致」的验收标准不受影响。
     */
    static final int MIN_CLUSTER_SIZE = 5;

    /** 每个主题展示的 top 概念数 */
    static final int TOP_CONCEPTS = 8;

    /** 每个主题展示的桥概念数 */
    static final int TOP_BRIDGES_PER_TOPIC = 5;

    /** 全局展示的桥概念数 */
    static final int TOP_GLOBAL_BRIDGES = 10;

    private GraphTopicAlgorithm() {
    }

    public static GraphTopicsVO cluster(GraphTopology topology) {
        GraphTopicsVO result = new GraphTopicsVO();
        List<String> nodes = topology == null || topology.nodes() == null ? List.of() : topology.nodes();
        List<GraphTopology.Edge> edges = topology == null || topology.edges() == null ? List.of() : topology.edges();
        Map<String, Integer> docCounts = topology == null || topology.docCounts() == null
                ? Map.of() : topology.docCounts();

        result.setNodeCount(nodes.size());
        result.setEdgeCount(edges.size());
        if (nodes.isEmpty()) {
            return result;
        }

        Map<String, Integer> index = new HashMap<>();
        for (String name : nodes) {
            index.putIfAbsent(name, index.size());
        }
        int n = index.size();
        String[] names = new String[n];
        for (Map.Entry<String, Integer> e : index.entrySet()) {
            names[e.getValue()] = e.getKey();
        }

        // 邻接表（Set 去重，见类注释）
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

        int[] label = propagate(n, adjacency);
        mergeSmall(n, adjacency, label);

        // 按标签分组；孤立节点（度 0）不参与聚簇，归入「未归类」
        Map<Integer, List<String>> groups = new LinkedHashMap<>();
        List<String> unclassified = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (adjacency.get(i).isEmpty()) {
                unclassified.add(names[i]);
            } else {
                groups.computeIfAbsent(label[i], k -> new ArrayList<>()).add(names[i]);
            }
        }

        List<List<String>> clusters = new ArrayList<>(groups.values());
        clusters.sort(Comparator.comparingInt((List<String> c) -> -c.size())
                .thenComparing(c -> c.get(0)));

        Map<String, Integer> clusterOf = new HashMap<>();
        List<GraphTopicsVO.Topic> topics = new ArrayList<>();
        for (int id = 0; id < clusters.size(); id++) {
            List<String> members = clusters.get(id);
            for (String m : members) {
                clusterOf.put(m, id);
            }
            topics.add(buildTopic(id, members, index, names, adjacency, docCounts));
        }

        // 桥：跨簇边。每条跨簇边给两端概念各记一票（票指向对方所在的簇）
        Map<String, Map<Integer, Integer>> crossEdges = new LinkedHashMap<>();
        for (GraphTopology.Edge edge : edges) {
            Integer a = index.get(edge.source());
            Integer b = index.get(edge.target());
            if (a == null || b == null || a.equals(b)) {
                continue;
            }
            Integer ca = clusterOf.get(names[a]);
            Integer cb = clusterOf.get(names[b]);
            if (ca == null || cb == null || ca.equals(cb)) {
                continue;
            }
            crossEdges.computeIfAbsent(names[a], k -> new HashMap<>()).merge(cb, 1, Integer::sum);
            crossEdges.computeIfAbsent(names[b], k -> new HashMap<>()).merge(ca, 1, Integer::sum);
        }
        result.setBridgeCount(crossEdges.size());

        // 填每个主题的桥明细 + 全局桥排行（按「概念总共牵出多少条跨主题边」）
        Map<String, Integer> bridgeTotals = new HashMap<>();
        for (Map.Entry<String, Map<Integer, Integer>> entry : crossEdges.entrySet()) {
            String concept = entry.getKey();
            int total = 0;
            for (Map.Entry<Integer, Integer> target : entry.getValue().entrySet()) {
                int targetId = target.getKey();
                String targetName = targetId >= 0 && targetId < topics.size()
                        ? topics.get(targetId).getName() : "未归类";
                GraphTopicsVO.TopicBridge bridge =
                        GraphTopicsVO.TopicBridge.of(concept, targetId, targetName, target.getValue());
                Integer home = clusterOf.get(concept);
                if (home != null && home >= 0 && home < topics.size()) {
                    topics.get(home).getBridges().add(bridge);
                }
                total += target.getValue();
            }
            bridgeTotals.put(concept, total);
        }
        for (GraphTopicsVO.Topic topic : topics) {
            topic.getBridges().sort(Comparator.comparingInt((GraphTopicsVO.TopicBridge b) -> -b.getEdges())
                    .thenComparing(GraphTopicsVO.TopicBridge::getConcept));
            topic.setBridges(limit(topic.getBridges(), TOP_BRIDGES_PER_TOPIC));
        }
        List<String> bridgeConcepts = new ArrayList<>(crossEdges.keySet());
        bridgeConcepts.sort(Comparator.comparingInt((String c) -> -bridgeTotals.get(c)).thenComparing(c -> c));
        List<GraphTopicsVO.TopicBridge> globalBridges = new ArrayList<>();
        for (String concept : limit(bridgeConcepts, TOP_GLOBAL_BRIDGES)) {
            Integer home = clusterOf.get(concept);
            String homeName = home != null && home >= 0 && home < topics.size()
                    ? topics.get(home).getName() : "未归类";
            globalBridges.add(GraphTopicsVO.TopicBridge.of(
                    concept, home == null ? -1 : home, homeName, bridgeTotals.get(concept)));
        }
        result.setBridges(globalBridges);

        // 未归类簇（id=-1）排最后
        if (!unclassified.isEmpty()) {
            GraphTopicsVO.Topic orphan = new GraphTopicsVO.Topic();
            orphan.setId(-1);
            orphan.setName("未归类");
            orphan.setSize(unclassified.size());
            orphan.setLeafCount(0);
            List<String> sorted = new ArrayList<>(unclassified);
            sorted.sort(Comparator.naturalOrder());
            for (String name : sorted) {
                orphan.getTopConcepts().add(GraphTopicsVO.Concept.of(name, 0,
                        docCounts.getOrDefault(name, 0)));
            }
            orphan.setTopConcepts(limit(orphan.getTopConcepts(), TOP_CONCEPTS));
            topics.add(orphan);
        }

        int largest = clusters.isEmpty() ? 0 : clusters.get(0).size();
        result.setClusterCount(clusters.size());
        result.setLargestClusterSize(largest);
        result.setLargestClusterShare(n == 0 ? 0 : Math.round((double) largest / n * 10000) / 10000.0);
        result.setLeafCount((int) adjacency.stream().filter(s -> s.size() == 1).count());
        result.setTopics(topics);

        // assignments：概念 → 主题 id（前端图谱着色直接吃这个 map；-1 = 未归类）
        Map<String, Integer> assignments = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            assignments.put(names[i], clusterOf.getOrDefault(names[i], -1));
        }
        result.setAssignments(assignments);
        return result;
    }

    /** 标签传播主循环。返回每个节点的最终标签（值是某个节点下标） */
    static int[] propagate(int n, List<Set<Integer>> adjacency) {
        int[] label = new int[n];
        for (int i = 0; i < n; i++) {
            label[i] = i; // 初始：每人一个唯一标签
        }
        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
            boolean changed = false;
            Map<Integer, Integer> votes = new HashMap<>();
            for (int i = 0; i < n; i++) {
                Set<Integer> neighbors = adjacency.get(i);
                if (neighbors.isEmpty()) {
                    continue;
                }
                votes.clear();
                for (int nb : neighbors) {
                    votes.merge(label[nb], 1, Integer::sum);
                }
                int best = -1;
                int bestVotes = 0;
                for (Map.Entry<Integer, Integer> v : votes.entrySet()) {
                    int candidate = v.getKey();
                    if (v.getValue() > bestVotes
                            || (v.getValue() == bestVotes && candidate < best)) {
                        best = candidate;
                        bestVotes = v.getValue();
                    }
                }
                if (best >= 0 && best != label[i]) {
                    label[i] = best;
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
        return label;
    }

    /**
     * 小簇合并后处理：把规模 &lt; {@link #MIN_CLUSTER_SIZE} 的簇并入「跨簇联系最紧」的邻居簇。
     *
     * <p>规则（全部确定性，不引入随机）：
     * <ol>
     *   <li>每轮先统计各标签的成员数，挑出最小的那个小簇（平局取标签值小者）；</li>
     *   <li>该簇全体成员按「邻居里落在其他簇的标签票数」投票，票多者胜、平局取标签值小者，
     *       整簇改判给胜者；</li>
     *   <li>若整簇对外零联系（自成一体的小连通分量），无法合并，记入黑名单跳过；</li>
     *   <li>循环直到没有可合并的小簇。</li>
     * </ol>
     * 孤立节点（度 0）不在此处理——它们在上层就被摘出去归「未归类」了。
     */
    static void mergeSmall(int n, List<Set<Integer>> adjacency, int[] label) {
        Set<Integer> unmergeable = new HashSet<>();
        while (true) {
            Map<Integer, Integer> sizes = new HashMap<>();
            for (int i = 0; i < n; i++) {
                sizes.merge(label[i], 1, Integer::sum);
            }
            int target = -1;
            int targetSize = MIN_CLUSTER_SIZE;
            for (Map.Entry<Integer, Integer> e : sizes.entrySet()) {
                int lab = e.getKey();
                if (e.getValue() < targetSize && !unmergeable.contains(lab)) {
                    target = lab;
                    targetSize = e.getValue();
                }
            }
            if (target < 0) {
                return;
            }
            // 统计小簇成员对外部标签的投票
            Map<Integer, Integer> votes = new HashMap<>();
            List<Integer> members = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (label[i] == target) {
                    members.add(i);
                }
            }
            for (int m : members) {
                for (int nb : adjacency.get(m)) {
                    if (label[nb] != target) {
                        votes.merge(label[nb], 1, Integer::sum);
                    }
                }
            }
            int winner = -1;
            int winnerVotes = 0;
            for (Map.Entry<Integer, Integer> v : votes.entrySet()) {
                if (v.getValue() > winnerVotes
                        || (v.getValue() == winnerVotes && v.getKey() < winner)) {
                    winner = v.getKey();
                    winnerVotes = v.getValue();
                }
            }
            if (winner < 0) {
                unmergeable.add(target); // 对外零联系的小连通分量，保持原样
                continue;
            }
            for (int m : members) {
                label[m] = winner;
            }
        }
    }

    private static GraphTopicsVO.Topic buildTopic(int id, List<String> members,
                                                  Map<String, Integer> index, String[] names,
                                                  List<Set<Integer>> adjacency,
                                                  Map<String, Integer> docCounts) {
        GraphTopicsVO.Topic topic = new GraphTopicsVO.Topic();
        topic.setId(id);
        topic.setSize(members.size());

        Set<String> memberSet = new LinkedHashSet<>(members);
        int edgeSum = 0;
        int leafCount = 0;
        List<GraphTopicsVO.Concept> concepts = new ArrayList<>();
        for (String m : members) {
            Integer idx = index.get(m);
            if (idx == null) {
                continue;
            }
            int inCluster = 0;
            for (int nb : adjacency.get(idx)) {
                if (memberSet.contains(names[nb])) {
                    inCluster++;
                }
            }
            if (inCluster == 1) {
                leafCount++;
            }
            edgeSum += inCluster;
            concepts.add(GraphTopicsVO.Concept.of(m, inCluster, docCounts.getOrDefault(m, 0)));
        }
        topic.setEdgeCount(edgeSum / 2); // 每条簇内边被两端各数一次
        topic.setLeafCount(leafCount);

        concepts.sort(Comparator.comparingInt((GraphTopicsVO.Concept c) -> -c.getDegree())
                .thenComparing(GraphTopicsVO.Concept::getName));
        topic.setName(concepts.isEmpty() ? members.get(0) : concepts.get(0).getName());
        topic.setTopConcepts(limit(concepts, TOP_CONCEPTS));
        return topic;
    }

    private static <T> List<T> limit(List<T> list, int max) {
        return list.size() <= max ? list : new ArrayList<>(list.subList(0, max));
    }
}
