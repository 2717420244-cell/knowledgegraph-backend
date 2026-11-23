package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.ChatTurn;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对话历史渲染的规则测试。
 *
 * <p>这些断言对应「多轮对话」里最容易悄悄坏掉的三件事：
 * 轮数没有上限（烧 token）、长答案没有截断（挤掉图谱依据）、换行没压平（Prompt 结构被搅乱）。
 */
class PromptHistoryTest {

    private static ChatTurn turn(String q, String a) {
        return new ChatTurn(q, a);
    }

    @Test
    void 没有历史时返回空串() {
        assertEquals("", PromptHistory.render(List.of(), 3, 120, 400));
        assertEquals("", PromptHistory.render(null, 3, 120, 400));
    }

    @Test
    void 最多只带最近三轮() {
        List<ChatTurn> turns = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            turns.add(turn("问题" + i, "答案" + i));
        }

        String block = PromptHistory.render(turns, 3, 120, 400);

        // 第 1、2 轮应被裁掉，第 3～5 轮保留
        assertFalse(block.contains("问题1"), "过早的轮次不该进 Prompt");
        assertFalse(block.contains("问题2"), "过早的轮次不该进 Prompt");
        assertTrue(block.contains("问题3"), "最近三轮应保留");
        assertTrue(block.contains("问题5"), "最近三轮应保留");
        // 三轮 = 三组「用户/助手」
        assertEquals(3, block.split("用户：", -1).length - 1);
        assertEquals(3, block.split("助手：", -1).length - 1);
    }

    @Test
    void 长答案被截断并加省略号() {
        String longAnswer = "答".repeat(1000);
        String block = PromptHistory.render(List.of(turn("问题", longAnswer)), 3, 120, 400);

        assertTrue(block.contains("…"), "超长答案应带省略号");
        assertFalse(block.contains("答".repeat(401)), "答案应截断到 400 字以内");
    }

    @Test
    void 问题与答案里的换行空白被压平() {
        String block = PromptHistory.render(List.of(turn("问题\n第二行", "答案\n\n  带缩进  的正文")), 3, 120, 400);

        assertTrue(block.contains("用户：问题 第二行"), "问题应压成一行");
        assertTrue(block.contains("助手：答案 带缩进 的正文"), "答案应压成一行");
    }

    @Test
    void 小节标题说明事实仍以图谱为准() {
        String block = PromptHistory.render(List.of(turn("q", "a")), 3, 120, 400);
        assertTrue(block.startsWith("【对话历史】"), "应以小节标题开头，便于模型分段理解");
        assertTrue(block.contains("事实仍以图谱链路与笔记原文为准"), "应约束模型别拿上文当唯一事实来源");
    }
}
