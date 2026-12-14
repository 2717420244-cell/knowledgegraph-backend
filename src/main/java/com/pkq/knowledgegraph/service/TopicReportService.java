package com.pkq.knowledgegraph.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import dev.langchain4j.model.chat.ChatLanguageModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

/**
 * 社区报告：给每个主题写一份「这块讲了什么、断在哪、先看谁」。
 *
 * <p>为什么需要这一层：{@link GraphTopicAlgorithm} 聚出了簇，但簇名只是「簇内度数最高的概念」，
 * 主题页点开是一堆 chip —— 用户看到的是「有什么」，不是「这一块我写到哪、缺什么」。
 * 这正是 GraphRAG 与普通 RAG 的分界线：普通 RAG 只能拼原文片段，答不了「整体」问题。
 *
 * <p>三个刻意决定：
 * <ol>
 *   <li><b>证据先行</b>：送给模型的不是原文，而是算好的结构事实（成员、关系类型分布、
 *       单线概念、跨主题连接）。模型只负责把它写成中文，不负责发现事实 ——
 *       这样「报告里说的每一句」都能回到某个计数或某条边，答辩才敢说「可核对」。</li>
 *   <li><b>异步 + 缓存</b>：生成一次 2—4 秒，9 个簇就是半分钟，不能放在页面请求里。
 *       报告按 signature 缓存在 Neo4j（图变了才重算），页面第一次只看到「生成中」。</li>
 *   <li><b>降级模板</b>：模型不可用（无 key / 余额不足 / 返回脏 JSON）时用确定性模板，
 *       宁可写得平，也不让主题页空一块 —— 而且 fallback 会标注 source=rule，
 *       不冒充分析结果。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TopicReportService {

    /** 同一份图最多试几次模型；失败 3 次就永久用确定性模板，避免每次刷新都撞同一个错 */
    static final int MAX_ATTEMPTS = 3;

    /** 送进 prompt 的成员上限（33 个点的簇全塞进去，prompt 会长到没必要） */
    static final int MAX_MEMBERS_IN_PROMPT = 26;

    /** 送进 prompt 的簇内关系条数上限 */
    static final int MAX_EDGES_IN_PROMPT = 24;

    /** summary 字数上限：再长主题卡一行放不下，用户也不会读 */
    static final int MAX_SUMMARY_LEN = 140;

    /**
     * 降级报告的有效期。
     *
     * <p>模型不可用时给出的是模板，它不该被永久缓存 —— 否则 key 修好之后，
     * 用户会一直看到「由结构统计生成」而不知道已经能生成真正的报告了。
     * 十分钟内复用（避免每次刷新都打一次外部接口），过期后重试一次。
     */
    static final long FALLBACK_TTL_MS = 10 * 60 * 1000L;

    private static final Set<String> DIRECTIONAL =
            Set.of("DEPENDS_ON", "IS_A", "USED_IN", "CREATED_BY");

    private final Neo4jClient neo4jClient;
    private final ChatLanguageModel chatLanguageModel;
    private final ObjectMapper objectMapper;

    /** 单线程：一次只生成一份，避免 9 个簇同时打模型（也就不会一起撞限流） */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "topic-report");
        t.setDaemon(true);
        return t;
    });

    /** 正在生成中的 (ownerId, topicId)，防止轮询把同一个主题排进队列好几次 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    /**
     * 给聚簇结果挂上报告。
     *
     * <p>缓存命中（signature 相同且不是「试满失败」的）就直接填；否则先填 pending，
     * 再丢进后台队列。请求线程永远不等模型。
     */
    public void attach(GraphTopicsVO result, GraphTopology topology, Long ownerId,
                       Map<String, String> descriptions) {
        if (result == null || result.getTopics().isEmpty()) {
            return;
        }
        Map<Integer, Cached> cache = loadCache(ownerId);
        Map<Integer, String> clusterNames = new HashMap<>();
        for (GraphTopicsVO.Topic topic : result.getTopics()) {
            clusterNames.put(topic.getId(), topic.getName());
        }

        for (GraphTopicsVO.Topic topic : result.getTopics()) {
            // 未归类（id < 0）不是真实主题，页面上也只是「N 个孤立概念」一行，不生成报告
            if (topic.getId() < 0) {
                continue;
            }
            Evidence evidence = buildEvidence(topic, topology, result.getAssignments(),
                    clusterNames, descriptions);
            Cached cached = cache.get(topic.getId());
            boolean usable = cached != null
                    && evidence.signature().equals(cached.signature())
                    && ("llm".equals(cached.source())
                    || (cached.attempts() >= MAX_ATTEMPTS
                    && cached.updatedAt() >= System.currentTimeMillis() - FALLBACK_TTL_MS));
            if (usable) {
                topic.setReport(cached.toReport());
                continue;
            }
            topic.setReport(pending(cached));
            enqueue(ownerId, evidence, cached == null ? 0 : cached.attempts());
        }
    }

    // ==================== 证据包 ====================

    /** 一个成员：名字、描述、被几篇提到、簇内度数 */
    public record Member(String name, String description, int docs, int degree) {
    }

    /**
     * 一份主题的结构事实。
     *
     * <p>它是纯数据 —— 单测直接拿它断言「哪些话是有依据的」，不需要 Neo4j 也不需要模型。
     */
    public record Evidence(int topicId, String clusterName, int size, int edgeCount, int leafCount,
                           List<Member> members, Map<String, Integer> relations,
                           List<String> edgeLines, List<String> leaves,
                           List<String> crosses, String signature) {

        /** 送给模型的「事实清单」。刻意用短行，别让模型读长段落（长段落它就开始自由发挥） */
        public String toPromptText() {
            StringBuilder sb = new StringBuilder();
            sb.append("主题：「").append(clusterName).append("」\n")
                    .append("规模：").append(size).append(" 个概念，").append(edgeCount)
                    .append(" 条内部关系");
            if (!relations.isEmpty()) {
                sb.append("（");
                sb.append(relations.entrySet().stream()
                        .map(e -> e.getKey() + " " + e.getValue())
                        .collect(Collectors.joining(" / ")));
                sb.append("）");
            }
            sb.append("；其中 ").append(leafCount).append(" 个概念只连一条边\n\n");

            sb.append("成员（概念 / 定义 / 被几篇笔记提到 / 簇内度数）：\n");
            for (Member m : members) {
                sb.append("- ").append(m.name());
                if (m.description() != null && !m.description().isBlank()) {
                    sb.append("：").append(trim(m.description(), 46));
                }
                sb.append("（").append(m.docs()).append(" 篇 / 度 ").append(m.degree()).append("）\n");
            }

            if (!edgeLines.isEmpty()) {
                sb.append("\n内部关系（抽样，按类型重要性排序）：\n");
                for (String line : edgeLines) {
                    sb.append("- ").append(line).append("\n");
                }
            }
            if (!leaves.isEmpty()) {
                sb.append("\n只连一条边的概念：").append(String.join("、", leaves)).append("\n");
            }
            if (!crosses.isEmpty()) {
                sb.append("\n跨主题连接（说明这块和哪些主题接壤）：\n");
                for (String line : crosses) {
                    sb.append("- ").append(line).append("\n");
                }
            }
            return sb.toString();
        }
    }

    /**
     * 从拓扑算出一个主题的证据包。
     *
     * <p>簇内度数、叶子、关系分布都在这里重算一遍，而不是复用 {@link GraphTopicsVO.Topic}
     * 里的字段：那些字段被 {@code TOP_CONCEPTS} 截断过（只留前 8 个），拿它统计会把
     * 「33 个概念里有 20 个只连一条边」说成「8 个里有 2 个」。
     */
    public static Evidence buildEvidence(GraphTopicsVO.Topic topic, GraphTopology topology,
                                         Map<String, Integer> assignments,
                                         Map<Integer, String> clusterNames,
                                         Map<String, String> descriptions) {
        List<String> members = new ArrayList<>();
        for (Map.Entry<String, Integer> e : assignments.entrySet()) {
            if (e.getValue() != null && e.getValue() == topic.getId()) {
                members.add(e.getKey());
            }
        }
        Set<String> memberSet = new LinkedHashSet<>(members);

        Map<String, Integer> degree = new HashMap<>();
        Map<String, Integer> relations = new LinkedHashMap<>();
        List<GraphTopology.Edge> intra = new ArrayList<>();
        List<String> crossLines = new ArrayList<>();
        Map<String, Map<String, Integer>> crossByCluster = new LinkedHashMap<>();

        if (topology != null && topology.edges() != null) {
            for (GraphTopology.Edge edge : topology.edges()) {
                boolean fromIn = memberSet.contains(edge.source());
                boolean toIn = memberSet.contains(edge.target());
                if (fromIn && toIn) {
                    intra.add(edge);
                    degree.merge(edge.source(), 1, Integer::sum);
                    degree.merge(edge.target(), 1, Integer::sum);
                    relations.merge(edge.relationship(), 1, Integer::sum);
                } else if (fromIn || toIn) {
                    // 跨主题连接：记在「本主题这一端」的概念名下，用于判断这块接壤到哪
                    String mine = fromIn ? edge.source() : edge.target();
                    String theirs = fromIn ? edge.target() : edge.source();
                    Integer theirCluster = assignments.get(theirs);
                    if (theirCluster == null || theirCluster < 0) {
                        continue;
                    }
                    String theirName = clusterNames.getOrDefault(theirCluster, "另一主题");
                    if (theirName.equals(topic.getName())) {
                        continue;
                    }
                    crossByCluster.computeIfAbsent(mine, k -> new LinkedHashMap<>())
                            .merge(theirName, 1, Integer::sum);
                }
            }
        }

        List<Member> memberList = new ArrayList<>();
        for (String name : members) {
            memberList.add(new Member(name,
                    descriptions == null ? "" : descriptions.getOrDefault(name, ""),
                    topology == null || topology.docCounts() == null ? 0
                            : topology.docCounts().getOrDefault(name, 0),
                    degree.getOrDefault(name, 0)));
        }
        memberList.sort(Comparator.comparingInt((Member m) -> -m.degree())
                .thenComparing(Member::name));

        List<String> leaves = memberList.stream()
                .filter(m -> m.degree() == 1)
                .map(Member::name)
                .limit(12)
                .collect(Collectors.toList());

        // 关系按「有方向 > 无方向」排，同类型内按概念名，保证两次生成喂进去的是同一份事实
        List<GraphTopology.Edge> ordered = new ArrayList<>(intra);
        ordered.sort(Comparator
                .comparingInt((GraphTopology.Edge e) -> DIRECTIONAL.contains(e.relationship()) ? 0 : 1)
                .thenComparing(GraphTopology.Edge::source)
                .thenComparing(GraphTopology.Edge::target));
        List<String> edgeLines = ordered.stream()
                .limit(MAX_EDGES_IN_PROMPT)
                .map(e -> e.source() + " -[" + e.relationship() + "]-> " + e.target())
                .collect(Collectors.toList());

        List<Map.Entry<String, Map<String, Integer>>> crossOrdered =
                new ArrayList<>(crossByCluster.entrySet());
        crossOrdered.sort(Comparator.comparingInt((Map.Entry<String, Map<String, Integer>> e) ->
                -e.getValue().values().stream().mapToInt(Integer::intValue).sum())
                .thenComparing(Map.Entry::getKey));
        for (Map.Entry<String, Map<String, Integer>> entry : crossOrdered) {
            if (crossLines.size() >= 8) {
                break;
            }
            String targets = entry.getValue().entrySet().stream()
                    .map(t -> t.getKey() + "（" + t.getValue() + " 条）")
                    .collect(Collectors.joining("、"));
            crossLines.add(entry.getKey() + " → " + targets);
        }

        List<Member> promptMembers = memberList.size() <= MAX_MEMBERS_IN_PROMPT
                ? memberList : memberList.subList(0, MAX_MEMBERS_IN_PROMPT);

        return new Evidence(topic.getId(), topic.getName(), members.size(), intra.size(),
                countLeaves(memberList), promptMembers, relations, edgeLines, leaves, crossLines,
                signature(topic.getId(), members.size(), intra.size(), memberList));
    }

    private static int countLeaves(List<Member> members) {
        return (int) members.stream().filter(m -> m.degree() == 1).count();
    }

    /**
     * 缓存键：图一变就失效。
     *
     * <p>用「规模 + 边数 + 前 12 个成员（名与度数）」而不是整张图的哈希：
     * 后者只要有一篇笔记重解析就会全量重算 9 份报告，白花钱；前者只重算真的变了的那几簇。
     */
    static String signature(int topicId, int size, int edgeCount, List<Member> members) {
        StringBuilder sb = new StringBuilder();
        sb.append(topicId).append('|').append(size).append('|').append(edgeCount).append('|');
        members.stream().limit(12).forEach(m ->
                sb.append(m.name()).append(':').append(m.degree()).append(';'));
        try {
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            // 理论上不会发生：MD5 一定存在。真发生了就让它每次都重算，比缓存错乱安全
            return sb.toString();
        }
    }

    // ==================== 生成 ====================

    private void enqueue(Long ownerId, Evidence evidence, int attempts) {
        String key = ownerId + ":" + evidence.topicId();
        if (!inFlight.add(key)) {
            return;
        }
        worker.schedule(() -> {
            try {
                generate(ownerId, evidence, attempts);
            } catch (Exception e) {
                log.warn("社区报告生成失败: topic={}, err={}", evidence.topicId(), e.getMessage());
            } finally {
                inFlight.remove(key);
            }
        }, 0, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void generate(Long ownerId, Evidence evidence, int attempts) {
        GraphTopicsVO.TopicReport report;
        String source;
        int nextAttempts = attempts + 1;
        try {
            String raw = chatLanguageModel.generate(prompt(evidence));
            report = parse(raw, evidence);
            source = "llm";
        } catch (Exception e) {
            log.warn("社区报告降级为模板: topic={}, attempts={}, err={}",
                    evidence.topicId(), nextAttempts, e.getMessage());
            report = fallback(evidence);
            source = "rule";
        }
        report.setSource(source);
        report.setStatus("llm".equals(source) ? "ready" : "fallback");
        report.setGeneratedAt(System.currentTimeMillis());
        save(ownerId, evidence, report, nextAttempts);
        log.info("社区报告已生成: topic={}, source={}, attempts={}",
                evidence.topicId(), source, nextAttempts);
    }

    static String prompt(Evidence evidence) {
        return """
                你是个人知识库的复习助手。下面是一个主题的结构事实，请据此写一份简短报告。

                硬性要求：
                1. 只使用「成员」里出现的概念名，不要引入任何外部知识，不要编造关系；
                2. 每条判断都必须能在给定事实上找到依据（某个计数、某条关系、某个单线概念）；
                3. 说「断在哪」时必须点出具体概念名，不要写「部分概念」这种空话；
                4. 输出严格 JSON，不要代码块、不要解释。

                JSON 字段：
- suggestedName：这个主题更准确的名字，中文 ≤12 字、英文按词保留（≤22 字符），能概括整块内容（不要直接用某个成员名，除非它确实是整块的统称）
                - summary：≤90 字，说清这块在讲什么、写到什么程度
                - clear：数组，1—2 条，每条 ≤40 字，说「用户写清了什么」
                - gaps：数组，1—3 条，每条 ≤45 字，说「断在哪」，必须带概念名
                - order：数组，2—6 个概念名，必须是成员，表示建议先看谁（没有前置的先、被依赖的后）
                - question：≤25 字，一个用户可以直接问这一块的问题

                事实如下：
                """ + evidence.toPromptText();
    }

    /**
     * 解析模型输出。
     *
     * <p>三道防线：脏 JSON 清洗、字段长度截断、order 必须来自成员 ——
     * 最后一条尤其重要：模型很喜欢把「细胞」写成「细胞的结构」，而那在图上不存在，
     * 点进去就是 404。
     */
    GraphTopicsVO.TopicReport parse(String raw, Evidence evidence) throws Exception {
        String json = cleanJson(raw);
        Generated generated = objectMapper.readValue(json, Generated.class);
        GraphTopicsVO.TopicReport report = new GraphTopicsVO.TopicReport();
        report.setSuggestedName(clipName(generated.suggestedName));
        report.setSummary(clip(generated.summary, MAX_SUMMARY_LEN));
        report.setClear(clipList(generated.clear, 3, 45));
        report.setGaps(clipList(generated.gaps, 3, 50));
        report.setOrder(filterToMembers(generated.order, evidence));
        report.setQuestion(clip(generated.question, 30));
        if (report.getSummary() == null || report.getSummary().isBlank()) {
            throw new IllegalStateException("模型没给出 summary");
        }
        return report;
    }

    /** 只保留出现在成员里的顺序建议；顺序本身保留模型给的先后 */
    static List<String> filterToMembers(List<String> order, Evidence evidence) {
        if (order == null || order.isEmpty()) {
            return List.of();
        }
        Set<String> names = evidence.members().stream().map(Member::name)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<String> result = new ArrayList<>();
        for (String name : order) {
            if (name != null && names.contains(name.trim()) && !result.contains(name.trim())) {
                result.add(name.trim());
            }
        }
        return result;
    }

    /**
     * 无模型时的确定性模板。
     *
     * <p>写得不漂亮，但每一句都是计数：规模、关系分布、单线概念、跨主题连接。
     * 前端会把 source=rule 标出来，不冒充模型分析。
     */
    static GraphTopicsVO.TopicReport fallback(Evidence evidence) {
        GraphTopicsVO.TopicReport report = new GraphTopicsVO.TopicReport();
        List<Member> top = evidence.members();
        String head = top.isEmpty() ? evidence.clusterName() : top.get(0).name();
        report.setSuggestedName(null);
        report.setSummary("这一块有 " + evidence.size() + " 个概念、" + evidence.edgeCount()
                + " 条内部关系，其中 " + evidence.leafCount() + " 个概念只连一条边。"
                + "最中心的是「" + head + "」。");
        if (!evidence.relations().isEmpty()) {
            String main = evidence.relations().entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse("");
            report.setClear(List.of("关系以 " + main + " 为主（"
                    + evidence.relations().getOrDefault(main, 0) + " 条）。"));
        }
        List<String> gaps = new ArrayList<>();
        if (!evidence.leaves().isEmpty()) {
            gaps.add("「" + String.join("」「", evidence.leaves().subList(0,
                    Math.min(4, evidence.leaves().size()))) + "」只连一条边。");
        }
        if (evidence.crosses().isEmpty()) {
            gaps.add("这一块没有连到其他主题。");
        }
        report.setGaps(gaps);
        report.setOrder(evidence.members().stream().limit(4).map(Member::name)
                .collect(Collectors.toList()));
        report.setQuestion("「" + head + "」这一块我还漏了什么？");
        report.setSource("rule");
        report.setStatus("fallback");
        report.setGeneratedAt(System.currentTimeMillis());
        return report;
    }

    // ==================== 缓存（Neo4j）====================

    private record Cached(int topicId, String signature, String status, String source,
                          String suggestedName, String summary, List<String> clear,
                          List<String> gaps, List<String> order, String question,
                          int attempts, long updatedAt) {

        GraphTopicsVO.TopicReport toReport() {
            GraphTopicsVO.TopicReport report = new GraphTopicsVO.TopicReport();
            report.setSuggestedName(suggestedName);
            report.setSummary(summary);
            report.setClear(clear);
            report.setGaps(gaps);
            report.setOrder(order);
            report.setQuestion(question);
            report.setStatus(status);
            report.setSource(source);
            report.setGeneratedAt(updatedAt);
            return report;
        }
    }

    private Map<Integer, Cached> loadCache(Long ownerId) {
        Map<Integer, Cached> result = new HashMap<>();
        try {
            neo4jClient.query("""
                            MATCH (r:TopicReport {ownerId: $ownerId})
                            RETURN r.topicId AS topicId, r.signature AS signature,
                                   r.status AS status, r.source AS source,
                                   r.suggestedName AS suggestedName, r.summary AS summary,
                                   r.clearJson AS clearJson, r.gapsJson AS gapsJson,
                                   r.orderJson AS orderJson, r.question AS question,
                                   r.attempts AS attempts, r.updatedAt AS updatedAt
                            """)
                    .bind(ownerId).to("ownerId")
                    .fetch()
                    .all()
                    .forEach(row -> {
                        int topicId = ((Number) row.get("topicId")).intValue();
                        result.put(topicId, new Cached(
                                topicId,
                                str(row.get("signature")),
                                str(row.get("status")),
                                str(row.get("source")),
                                str(row.get("suggestedName")),
                                str(row.get("summary")),
                                readList(row.get("clearJson")),
                                readList(row.get("gapsJson")),
                                readList(row.get("orderJson")),
                                str(row.get("question")),
                                row.get("attempts") == null ? 0
                                        : ((Number) row.get("attempts")).intValue(),
                                row.get("updatedAt") == null ? 0L
                                        : ((Number) row.get("updatedAt")).longValue()));
                    });
        } catch (Exception e) {
            log.warn("读取社区报告缓存失败（将重新生成）: {}", e.getMessage());
        }
        return result;
    }

    private void save(Long ownerId, Evidence evidence, GraphTopicsVO.TopicReport report,
                      int attempts) {
        try {
            neo4jClient.query("""
                            MERGE (r:TopicReport {ownerId: $ownerId, topicId: $topicId})
                            SET r.signature = $signature, r.status = $status, r.source = $source,
                                r.suggestedName = $suggestedName, r.summary = $summary,
                                r.clearJson = $clearJson, r.gapsJson = $gapsJson,
                                r.orderJson = $orderJson, r.question = $question,
                                r.attempts = $attempts, r.updatedAt = $updatedAt
                            """)
                    .bind(ownerId).to("ownerId")
                    .bind(evidence.topicId()).to("topicId")
                    .bind(evidence.signature()).to("signature")
                    .bind(report.getStatus()).to("status")
                    .bind(report.getSource()).to("source")
                    .bind(nz(report.getSuggestedName())).to("suggestedName")
                    .bind(nz(report.getSummary())).to("summary")
                    .bind(writeList(report.getClear())).to("clearJson")
                    .bind(writeList(report.getGaps())).to("gapsJson")
                    .bind(writeList(report.getOrder())).to("orderJson")
                    .bind(nz(report.getQuestion())).to("question")
                    .bind(attempts).to("attempts")
                    .bind(report.getGeneratedAt()).to("updatedAt")
                    .run();
        } catch (Exception e) {
            log.warn("社区报告写入失败（不影响本次响应）: {}", e.getMessage());
        }
    }

    private GraphTopicsVO.TopicReport pending(Cached cached) {
        GraphTopicsVO.TopicReport report = new GraphTopicsVO.TopicReport();
        report.setStatus("pending");
        // 旧报告不丢：显示原来那份，同时后台重算，页面不会突然空一块
        if (cached != null) {
            report.setSuggestedName(cached.suggestedName());
            report.setSummary(cached.summary());
            report.setClear(cached.clear());
            report.setGaps(cached.gaps());
            report.setOrder(cached.order());
            report.setQuestion(cached.question());
            report.setSource(cached.source());
            report.setGeneratedAt(cached.updatedAt());
        }
        return report;
    }

    // ==================== 小工具 ====================

    /** 大模型常把 JSON 包在代码块里、前后带解释；统一削成纯 JSON */
    private String cleanJson(String raw) {
        String json = raw == null ? "" : raw.trim();
        if (json.startsWith("```")) {
            json = json.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("```\\s*$", "").trim();
        }
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("返回内容中找不到 JSON");
        }
        return json.substring(start, end + 1);
    }

    private String writeList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> readList(Object raw) {
        if (raw == null) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(String.valueOf(raw),
                    objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static List<String> clipList(List<String> values, int max, int len) {
        if (values == null) {
            return List.of();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(v -> clip(stripLabel(v), len))
                .limit(max)
                .collect(Collectors.toList());
    }

    /**
     * 去掉模型自带的「写清了 / 断在哪」前缀。
     *
     * <p>页面上每一行的标签就是这个意思，条目里再写一遍会变成「写清了 写清了…」。
     * 这是实测出来的：第一份真实报告里每条都以「写清了」开头。
     */
    private static String stripLabel(String value) {
        return value.trim().replaceFirst("^(写清了?|已写清|断在哪|建议顺序)[：:、，,]?\\s*", "");
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /**
     * 建议名是给人看的标题，不能从词中间切断。
     *
     * <p>实测：英文名「Agent Harness」被按 12 个字符截成了「Agent Harnes」。
     * 中文字符信息密度高、12 字够用；英文名按词保留、放宽到 22 字符，
     * 超过 22 时退到最近的空格，不留半个单词。
     */
    static String clipName(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            // 模型偶尔给空串（实测 demo 的「成本核算」簇），前端的 v-if 只能隐藏非空值，
            // 这里统一成 null，缓存里也不会留下一个空字符串。
            return null;
        }
        long wide = trimmed.chars().filter(c -> c > 127).count();
        boolean ascii = wide * 3 < trimmed.length();
        int max = ascii ? 22 : 12;
        if (trimmed.length() <= max) {
            return trimmed;
        }
        String cut = trimmed.substring(0, max);
        int space = cut.lastIndexOf(' ');
        return (space > 0 ? cut.substring(0, space) : cut).trim();
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return "";
        }
        String single = value.replaceAll("\\s+", " ").trim();
        return single.length() <= max ? single : single.substring(0, max) + "…";
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 模型返回的 JSON 结构 */
    @lombok.Data
    static class Generated {
        private String suggestedName;
        private String summary;
        private List<String> clear;
        private List<String> gaps;
        private List<String> order;
        private String question;
    }
}
