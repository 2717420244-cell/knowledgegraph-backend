package com.pkq.knowledgegraph.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.model.vo.GraphTopicsVO;
import com.pkq.knowledgegraph.model.vo.GraphTopology;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 社区报告的纯函数部分：证据包、缓存键、顺序过滤、降级模板、模型输出清洗。
 *
 * <p>这一层刻意不碰 Neo4j 也不碰模型 —— 报告里每一句都能追到某个计数，
 * 所以「哪句话有依据」可以用一个合成图直接断言，而不是靠人工看页面。
 */
class TopicReportServiceTest {

    private static final TopicReportService SERVICE =
            new TopicReportService(null, null, new ObjectMapper());

    /** 三成员一块，外加一个邻居簇 X */
    private static GraphTopology topology() {
        List<GraphTopology.Edge> edges = new ArrayList<>();
        edges.add(new GraphTopology.Edge("甲", "DEPENDS_ON", "乙"));
        edges.add(new GraphTopology.Edge("乙", "IS_A", "丙"));
        // 跨主题：丙 连到别块里的 X
        edges.add(new GraphTopology.Edge("丙", "RELATED_TO", "X"));
        return new GraphTopology(List.of("甲", "乙", "丙", "X"), edges,
                Map.of("甲", 2, "乙", 3, "丙", 1, "X", 1));
    }

    private static GraphTopicsVO.Topic topic() {
        GraphTopicsVO.Topic topic = new GraphTopicsVO.Topic();
        topic.setId(0);
        topic.setName("乙");
        topic.setSize(3);
        return topic;
    }

    private static Map<String, Integer> assignments() {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("甲", 0);
        map.put("乙", 0);
        map.put("丙", 0);
        map.put("X", 1);
        return map;
    }

    private static TopicReportService.Evidence evidence() {
        return TopicReportService.buildEvidence(topic(), topology(), assignments(),
                Map.of(0, "乙", 1, "另一主题"),
                Map.of("甲", "第一个概念", "乙", "第二个概念"));
    }

    @Test
    @DisplayName("证据包只统计簇内边，跨簇边单独记成接壤")
    void evidenceCountsIntraEdgesOnly() {
        TopicReportService.Evidence evidence = evidence();

        assertEquals(3, evidence.size(), "成员数不含邻簇的 X");
        assertEquals(2, evidence.edgeCount(), "只有甲乙、乙丙两条两端都在簇内");
        assertEquals(Map.of("DEPENDS_ON", 1, "IS_A", 1), evidence.relations());
        assertEquals(2, evidence.leafCount(), "甲、丙 都是度 1（乙度 2）");

        // 度数：乙 2、甲 1、丙 1 → 叶子两个，平局按名字字典序（「丙」U+4E19 在「甲」U+7532 前）
        List<TopicReportService.Member> members = evidence.members();
        assertEquals("乙", members.get(0).name(), "度数最高的排第一，模型据此找中心");
        assertEquals(3, members.get(0).docs(), "乙 被 3 篇笔记提到，取自 topology.docCounts");
        assertEquals("丙", members.get(1).name());
        assertEquals(1, members.get(1).degree());
        assertEquals("甲", members.get(2).name());

        assertEquals(List.of("丙", "甲"), evidence.leaves());
        assertEquals(1, evidence.crosses().size());
        assertTrue(evidence.crosses().get(0).startsWith("丙 → 另一主题"),
                "跨主题连接按「本端概念 → 对端主题」记，实际=" + evidence.crosses());
    }

    @Test
    @DisplayName("集群名与对端簇同名时不算接壤（避免自指）")
    void evidenceSkipsSelfCluster() {
        TopicReportService.Evidence evidence = TopicReportService.buildEvidence(topic(), topology(),
                assignments(), Map.of(0, "乙", 1, "乙"), Map.of());
        assertTrue(evidence.crosses().isEmpty(), "对端簇名与本块同名，不应记成接壤");
    }

    @Test
    @DisplayName("缓存键对同一份图稳定，度数一变就失效")
    void signatureIsStableAndSensitive() {
        List<TopicReportService.Member> members = List.of(
                new TopicReportService.Member("甲", "", 2, 1),
                new TopicReportService.Member("乙", "", 3, 2));
        String a = TopicReportService.signature(0, 3, 2, members);
        String b = TopicReportService.signature(0, 3, 2, members);
        assertEquals(a, b, "同一份图两次算出的键必须相同，否则每次刷新都白花钱");

        List<TopicReportService.Member> changed = List.of(
                new TopicReportService.Member("甲", "", 2, 1),
                new TopicReportService.Member("乙", "", 3, 5));
        assertNotEquals(a, TopicReportService.signature(0, 3, 2, changed), "度数变了要重算");
        assertNotEquals(a, TopicReportService.signature(0, 4, 2, members), "规模变了要重算");
    }

    @Test
    @DisplayName("顺序建议只保留真实成员，去重且不打乱模型给的先后")
    void filterToMembersKeepsOnlyKnownNames() {
        TopicReportService.Evidence evidence = evidence();
        assertEquals(List.of("甲", "丙"),
                TopicReportService.filterToMembers(List.of("甲", "不存在", "甲", "丙"), evidence));
        assertEquals(List.of(), TopicReportService.filterToMembers(null, evidence));
        assertEquals(List.of(), TopicReportService.filterToMembers(List.of("不存在"), evidence));
    }

    @Test
    @DisplayName("降级模板每句都是计数，并自报 source=rule")
    void fallbackUsesCountsOnly() {
        GraphTopicsVO.TopicReport report = TopicReportService.fallback(evidence());

        assertEquals("rule", report.getSource());
        assertEquals("fallback", report.getStatus());
        assertTrue(report.getSummary().contains("3 个概念"), report.getSummary());
        assertTrue(report.getSummary().contains("2 条内部关系"), report.getSummary());
        assertTrue(report.getSummary().contains("最中心的是「乙」"), report.getSummary());
        assertEquals(1, report.getGaps().size());
        assertTrue(report.getGaps().get(0).contains("甲"), "缺口要点名具体概念：" + report.getGaps());
        assertTrue(report.getQuestion().contains("乙"));
    }

    @Test
    @DisplayName("模型输出带代码块与解释时也能解析，并按上限截断")
    void parseCleansFenceAndClips() throws Exception {
        String raw = """
                好的，这是报告：
                ```json
                {"suggestedName":"细胞结构与统一性","summary":"这块讲细胞的结构与统一性。",
                 "clear":["写清了甲依赖乙","写清：丙属于乙","三","四"],"gaps":["断在哪：丁只连一条边"],
                 "order":["甲","不存在","甲","乙"],"question":"细胞这块我漏了什么"}
                ```
                希望有帮助。
                """;
        GraphTopicsVO.TopicReport report = SERVICE.parse(raw, evidence());

        assertEquals("细胞结构与统一性", report.getSuggestedName());
        assertEquals(3, report.getClear().size(), "clear 最多 3 条");
        assertEquals("甲依赖乙", report.getClear().get(0), "条目自带的「写清了」前缀要去掉，否则页面出现「写清了 写清了」");
        assertEquals("丙属于乙", report.getClear().get(1));
        assertEquals("丁只连一条边", report.getGaps().get(0), "「断在哪」前缀同样去掉");
        assertEquals(List.of("甲", "乙"), report.getOrder(), "非法名被剔除、重复被去掉");
        assertEquals("细胞这块我漏了什么", report.getQuestion());
    }

    @Test
    @DisplayName("模型没给 summary 时不编造，交回调用方降级")
    void parseRejectsMissingSummary() {
        assertThrows(IllegalStateException.class,
                () -> SERVICE.parse("{\"suggestedName\":\"X\"}", evidence()));
        assertThrows(IllegalArgumentException.class,
                () -> SERVICE.parse("完全不是 JSON", evidence()));
    }

    @Test
    @DisplayName("英文建议名不从词中间切断（实测被切成 Agent Harnes）")
    void parseKeepsEnglishNameWhole() throws Exception {
        String raw = "{\"suggestedName\":\"Agent Harness\",\"summary\":\"围绕 Agent 的那层外壳。\"}";
        GraphTopicsVO.TopicReport report = SERVICE.parse(raw, evidence());

        assertEquals("Agent Harness", report.getSuggestedName(), "13 个字符的英文名不该被按 12 截断");
        assertEquals("Agent Harness", TopicReportService.clipName(" Agent Harness "), "首尾空白要去掉");
        assertTrue(TopicReportService.clipName("A Very Long English Topic Name Here").length() <= 22);
        assertFalse(TopicReportService.clipName("A Very Long English Topic Name").endsWith("Na"),
                "超长英文名要退到词边界");
        assertEquals("细胞结构与统一性", TopicReportService.clipName("细胞结构与统一性"), "12 字以内原样保留");
        assertNull(TopicReportService.clipName("   "), "模型给空串时要变 null，缓存里不留空字符串");
    }

    @Test
    @DisplayName("prompt 带上事实清单，并要求点名具体概念")
    void promptCarriesEvidence() {
        String prompt = TopicReportService.prompt(evidence());
        assertTrue(prompt.contains("只使用「成员」里出现的概念名"), "必须禁止外部知识");
        assertTrue(prompt.contains("- 甲"), "成员清单要进 prompt");
        assertTrue(prompt.contains("甲 -[DEPENDS_ON]-> 乙"), "关系样例要进 prompt");
        assertTrue(prompt.contains("只连一条边的概念：丙、甲"), prompt);
    }
}
