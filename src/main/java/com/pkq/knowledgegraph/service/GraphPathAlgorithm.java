package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphPathVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 学习路径：给定目标概念，沿 DEPENDS_ON 找出它的全部前置知识，并排出学习顺序。
 *
 * <p>语义约定：边 {@code A -DEPENDS_ON-> B} 读作「A 依赖 B」，所以学 A 之前要先学 B。
 * 目标 T 的前置集合 = 从 T 出发沿出边可达的所有节点（不含 T 自己）。
 *
 * <p>三步走，全是图算法，不调大模型：
 * <ol>
 *   <li>可达子图：BFS 圈出前置节点和它们之间的 DEPENDS_ON 边；</li>
 *   <li>Tarjan 强连通分量缩点：抽取出来的依赖可能有环（A 依赖 B、B 又依赖 A），
 *       环内概念没有先后之分，缩成一个点整体给同一层级，并单独列进 cycles 提示用户；</li>
 *   <li>缩点后的 DAG 上动态规划求层级：level = 1 + max(所有直接前置的 level)，
 *       没有前置的 level = 0（可以最先学）。steps 按 level 升序排，同层按名字字典序 ——
 *       排序完全确定，两次调用结果一致。</li>
 * </ol>
 *
 * <p>只沿「有先后语义」的两种边走：DEPENDS_ON（A 依赖 B ⇒ 先 B 后 A）和
 * IS_A（A 是 B 的一种 ⇒ 先 B 后 A）。两者都读作「source -[T]-> target，target 是前置」，
 * 所以共用同一套反向 BFS。RELATED_TO 是「相关」不是「依赖」，把它当依赖会把大量不相关
 * 的概念拖进路径（真图里 RELATED_TO 占 37.6%）。宁可路径短而准，不要长而水。
 *
 * <p>口径必须与 {@link ReviewOrderService#ORDER_RELATIONS} 保持一致：概念页的「学习路径」
 * 和自测的「按顺序复习」是同一件事，只认 DEPENDS_ON 会让两处给出不同的先后。
 */
public final class GraphPathAlgorithm {

    /** 学习路径只沿这两种边走（target 是 source 的前置） */
    static final String DEPENDS = "DEPENDS_ON";
    static final String IS_A = "IS_A";
    private static final Set<String> ORDER_RELATIONS = Set.of(DEPENDS, IS_A);

    /** 步数上限：防止目标概念是超级枢纽时把半张图塞进路径 */
    static final int MAX_STEPS = 100;

    private GraphPathAlgorithm() {
    }

    /**
     * 纯函数：给定拓扑和目标概念名，算出学习路径。单测直接喂合成图，不需要 Neo4j。
     */
    public static GraphPathVO path(GraphTopology topology, String target) {
        GraphPathVO result = new GraphPathVO();
        result.setTarget(target == null ? "" : target.trim());
        result.setSteps(List.of());
        result.setCycles(List.of());
        if (topology == null || topology.nodes() == null || topology.edges() == null
                || result.getTarget().isEmpty()) {
            return result;
        }

        List<String> nodes = topology.nodes();
        Map<String, Integer> index = new HashMap<>();
        for (String name : nodes) {
            index.putIfAbsent(name.trim(), index.size());
        }
        if (!index.containsKey(result.getTarget())) {
            return result; // 目标不在图里：空路径，不抛异常（概念页自己会报 404）
        }

        // ---------- 1. 有序边的有向邻接（Set 去重，忽略自环） ----------
        int n = index.size();
        List<Set<Integer>> dep = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            dep.add(new LinkedHashSet<>());
        }
        for (GraphTopology.Edge edge : topology.edges()) {
            if (!ORDER_RELATIONS.contains(edge.relationship())) {
                continue;
            }
            Integer a = index.get(edge.source().trim());
            Integer b = index.get(edge.target().trim());
            if (a == null || b == null || a.equals(b)) {
                continue;
            }
            dep.get(a).add(b);
        }

        int t = index.get(result.getTarget());

        // ---------- 2. 可达前置集合（BFS 沿出边） ----------
        Set<Integer> reached = new LinkedHashSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        queue.add(t);
        while (!queue.isEmpty()) {
            for (Integer next : dep.get(queue.poll())) {
                if (next != t && reached.add(next)) {
                    queue.add(next);
                }
            }
        }        // 子图节点 = 前置 ∪ {目标}，按节点号升序稳定编号；子图边 = 两端都在子图里的 DEPENDS_ON 边
        Set<Integer> subNodes = new LinkedHashSet<>(reached);
        subNodes.add(t);

        Map<Integer, Integer> subIdx = new HashMap<>();
        for (Integer node : subNodes.stream().sorted().toList()) {
            subIdx.put(node, subIdx.size());
        }
        int m = subIdx.size();
        List<Set<Integer>> subDep = new ArrayList<>(m);
        for (int i = 0; i < m; i++) {
            subDep.add(new LinkedHashSet<>());
        }
        int subEdgeCount = 0;
        for (Integer node : subIdx.keySet()) {
            for (Integer next : dep.get(node)) {
                Integer local = subIdx.get(next);
                if (local != null) {
                    // 关键：邻接表里存的是**子图局部编号**，不是全图编号 ——
                    // 直接塞全局编号会让后面按 m 开的数组全部越界
                    subDep.get(subIdx.get(node)).add(local);
                    subEdgeCount++;
                }
            }
        }

        String[] subNames = new String[m];
        for (Map.Entry<String, Integer> e : index.entrySet()) {
            Integer local = subIdx.get(e.getValue());
            if (local != null) {
                subNames[local] = e.getKey();
            }
        }

        // ---------- 3. Tarjan SCC 缩点 ----------
        int[] comp = tarjanScc(m, subDep);
        int compCount = 0;
        for (int c : comp) {
            compCount = Math.max(compCount, c + 1);
        }
        List<Set<Integer>> compNodes = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            compNodes.add(new LinkedHashSet<>());
        }
        for (int i = 0; i < m; i++) {
            compNodes.get(comp[i]).add(i);
        }
        // 缩点后的分量间 DAG（Set 去重：两个分量之间多条边只算一条）
        List<Set<Integer>> compDep = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            compDep.add(new LinkedHashSet<>());
        }
        for (int i = 0; i < m; i++) {
            for (Integer j : subDep.get(i)) {
                if (comp[i] != comp[j]) {
                    compDep.get(comp[i]).add(comp[j]);
                }
            }
        }

        // ---------- 4. DAG 上求层级：level(c) = 1 + max(level(直接前置)) ----------
        int[] compLevel = longestChainLevels(compCount, compDep);

        // ---------- 5. 环：size>1 的分量（自环在建邻接时已丢弃，不会出现）----------
        List<GraphPathVO.Cycle> cycles = new ArrayList<>();
        for (int c = 0; c < compCount; c++) {
            Set<Integer> members = compNodes.get(c);
            if (members.size() > 1) {
                List<String> names = new ArrayList<>();
                for (Integer node : members) {
                    names.add(subNames[node]);
                }
                names.sort(Comparator.naturalOrder());
                cycles.add(GraphPathVO.Cycle.of(names));
            }
        }
        cycles.sort(Comparator.comparing(c -> c.getMembers().get(0)));

        // ---------- 6. steps：前置节点（不含目标）按 level 升序、同层字典序 ----------
        List<GraphPathVO.Step> steps = new ArrayList<>();
        Map<String, Integer> docs = topology.docCounts() == null ? Map.of() : topology.docCounts();
        int tLocal = subIdx.get(t);
        for (int i = 0; i < m; i++) {
            if (i == tLocal) {
                continue;
            }
            String name = subNames[i];
            int level = compLevel[comp[i]];
            List<String> dependsOn = new ArrayList<>();
            for (Integer next : subDep.get(i)) {
                dependsOn.add(subNames[next]);
            }
            dependsOn.sort(Comparator.naturalOrder());
            List<String> requiredBy = new ArrayList<>();
            for (int j = 0; j < m; j++) {
                if (j != i && subDep.get(j).contains(i)) {
                    requiredBy.add(subNames[j]);
                }
            }
            requiredBy.sort(Comparator.naturalOrder());
            steps.add(GraphPathVO.Step.of(name, level, dependsOn, requiredBy,
                    docs.getOrDefault(name, 0)));
        }
        steps.sort(Comparator.comparingInt(GraphPathVO.Step::getLevel)
                .thenComparing(GraphPathVO.Step::getName));
        if (steps.size() > MAX_STEPS) {
            steps = steps.subList(0, MAX_STEPS);
        }

        result.setPrerequisiteCount(reached.size());
        result.setEdgeCount(subEdgeCount);
        result.setCyclicCount(cycles.isEmpty() ? 0
                : cycles.stream().mapToInt(c -> c.getMembers().size()).sum());
        result.setSteps(steps);
        result.setCycles(cycles);
        return result;
    }

    /** Tarjan 强连通分量（迭代版，防深递归栈溢出）。comp[i] = 节点 i 的分量号 */
    static int[] tarjanScc(int n, List<Set<Integer>> adjacency) {
        int[] comp = new int[n];
        java.util.Arrays.fill(comp, -1);
        int[] disc = new int[n];
        int[] low = new int[n];
        boolean[] onStack = new boolean[n];
        Deque<Integer> stack = new ArrayDeque<>();
        int[] time = {0};
        int[] compId = {0};

        for (int root = 0; root < n; root++) {
            if (comp[root] >= 0 || disc[root] != 0) {
                continue;
            }
            // 迭代 DFS：帧 = (节点, 邻居迭代器)
            Deque<int[]> callStack = new ArrayDeque<>();
            Deque<java.util.Iterator<Integer>> itStack = new ArrayDeque<>();
            disc[root] = low[root] = ++time[0];
            stack.push(root);
            onStack[root] = true;
            callStack.push(new int[]{root});
            itStack.push(adjacency.get(root).iterator());
            while (!callStack.isEmpty()) {
                int v = callStack.peek()[0];
                java.util.Iterator<Integer> it = itStack.peek();
                if (it.hasNext()) {
                    int w = it.next();
                    if (disc[w] == 0) {
                        disc[w] = low[w] = ++time[0];
                        stack.push(w);
                        onStack[w] = true;
                        callStack.push(new int[]{w});
                        itStack.push(adjacency.get(w).iterator());
                    } else if (onStack[w]) {
                        low[v] = Math.min(low[v], disc[w]);
                    }
                } else {
                    itStack.pop();
                    callStack.pop();
                    if (!callStack.isEmpty()) {
                        int parent = callStack.peek()[0];
                        low[parent] = Math.min(low[parent], low[v]);
                    }
                    if (low[v] == disc[v]) {
                        int w;
                        do {
                            w = stack.pop();
                            onStack[w] = false;
                            comp[w] = compId[0];
                        } while (w != v);
                        compId[0]++;
                    }
                }
            }
        }
        return comp;
    }

    /**
     * DAG 最长链层级：level(c) = 0 若 c 无前置，否则 1 + max(level(直接前置))。
     * Kahn 入度归零顺序推进，保证每个分量算 level 时它的全部前置都已定值。
     */
    static int[] longestChainLevels(int compCount, List<Set<Integer>> compDep) {
        int[] level = new int[compCount];
        int[] outDeg = new int[compCount]; // 反向图入度 = 正向出度
        List<Set<Integer>> reverse = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            reverse.add(new LinkedHashSet<>());
        }
        for (int c = 0; c < compCount; c++) {
            outDeg[c] = compDep.get(c).size();
            for (Integer next : compDep.get(c)) {
                reverse.get(next).add(c);
            }
        }
        Deque<Integer> ready = new ArrayDeque<>();
        for (int c = 0; c < compCount; c++) {
            if (outDeg[c] == 0) {
                ready.add(c);
            }
        }
        while (!ready.isEmpty()) {
            int c = ready.poll();
            for (Integer parent : reverse.get(c)) {
                level[parent] = Math.max(level[parent], level[c] + 1);
                if (--outDeg[parent] == 0) {
                    ready.add(parent);
                }
            }
        }
        return level;
    }
}
