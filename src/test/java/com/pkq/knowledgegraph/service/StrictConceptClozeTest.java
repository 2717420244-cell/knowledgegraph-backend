package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.GraphTopology;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 严格单概念复习的出题口径：题面与答案都必须落在这一个概念上。
 *
 * <p>纯函数级验证，不起 Spring、不连库——这几条断言正是「点了一个节点，考的却是别人」
 * 这个争议点的回归测试。
 */
class StrictConceptClozeTest {

    private static GraphTopology.Edge edge(String source, String relation, String target) {
        return new GraphTopology.Edge(source, relation, target);
    }

    @Test
    @DisplayName("每道题的答案都是被复习的那个概念")
    void answerIsAlwaysTheConcept() {
        Map<Long, String> texts = Map.of(
                1L, "真核细胞有细胞核，核内有染色体。真核生物包括动物、植物和真菌。",
                2L, "原核细胞没有核膜包被的细胞核，只有拟核这一区域。");
        List<GraphTopology.Edge> edges = new ArrayList<>(List.of(
                edge("真核生物", "IS_A", "真核细胞"),
                edge("真核生物", "DEPENDS_ON", "细胞核")));
        List<String> universe = List.of("真核生物", "真核细胞", "原核细胞", "细胞核");

        List<ReviewQuestionService.ReviewQuestion> questions = ReviewQuestionService.clozeForConcept(
                edges, texts, "真核生物", Set.of(), universe, 5, new Random(7));

        assertFalse(questions.isEmpty(), "笔记里有含「真核生物」的句子，应该出得了题");
        for (ReviewQuestionService.ReviewQuestion q : questions) {
            assertEquals(ReviewQuestionService.QuestionType.CLOZE, q.type());
            assertEquals("真核生物", q.correctKey(), "正确答案必须是被复习的概念");
            assertEquals("真核生物", q.subject());
            assertFalse(q.prompt().contains("真核生物"), "挖空后题面不应再出现完整名字");
        }
    }

    @Test
    @DisplayName("只从含该概念名的句子出题，不拿别人的句子充数")
    void onlySentencesMentioningTheConcept() {
        Map<Long, String> texts = Map.of(
                1L, "显微镜的目镜越长放大倍数越小。",
                2L, "真核细胞有细胞核，核内有染色体。");
        List<String> universe = List.of("显微镜", "目镜", "物镜", "反光镜", "光圈", "放大倍数");

        List<ReviewQuestionService.ReviewQuestion> questions = ReviewQuestionService.clozeForConcept(
                List.of(edge("显微镜", "USED_IN", "观察细胞")), texts, "显微镜",
                Set.of(), universe, 5, new Random(3));

        assertEquals(1, questions.size(), "只有一句提到「显微镜」，就只该出 1 题");
        assertEquals("显微镜", questions.get(0).correctKey());
        assertTrue(questions.get(0).prompt().contains("目镜") || questions.get(0).prompt().contains("放大"),
                "题面应该还是那句原文，只是把「显微镜」挖掉");
    }

    @Test
    @DisplayName("素材不足时少出题，不换成别的概念")
    void neverPadsWithOtherConcepts() {
        Map<Long, String> texts = Map.of(1L, "细胞壁的主要成分是纤维素和果胶。");
        List<String> universe = List.of("细胞壁", "纤维素", "细胞膜", "细胞核");

        List<ReviewQuestionService.ReviewQuestion> questions = ReviewQuestionService.clozeForConcept(
                List.of(edge("细胞壁", "IS_A", "细胞结构")), texts, "细胞壁",
                Set.of(), universe, 10, new Random(11));

        assertTrue(questions.size() <= 1, "只有一句素材，最多 1 题");
        for (ReviewQuestionService.ReviewQuestion q : questions) {
            assertEquals("细胞壁", q.correctKey());
        }
    }

    @Test
    @DisplayName("笔记里没有这个概念时不出题")
    void noMaterialNoQuestion() {
        Map<Long, String> texts = Map.of(1L, "细胞壁的主要成分是纤维素和果胶。");
        List<String> universe = List.of("细胞壁", "纤维素", "细胞膜");

        List<ReviewQuestionService.ReviewQuestion> questions = ReviewQuestionService.clozeForConcept(
                List.of(edge("细胞壁", "IS_A", "细胞结构")), texts, "核糖体",
                Set.of(), universe, 10, new Random(5));

        assertTrue(questions.isEmpty(), "「核糖体」没在正文里出现过，不该凭空造题");
    }
}
