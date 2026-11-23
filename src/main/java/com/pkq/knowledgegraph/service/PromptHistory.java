package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.ChatTurn;

import java.util.List;

/**
 * 把对话历史渲染成 Prompt 里的一小节。
 *
 * <p>单独抽成一个纯函数类，是为了能脱离 Neo4j / 大模型单测：
 * 「只带最近 N 轮」「答案截断」「换行压平」这三条规则都是易错点，
 * 而它们跟检索完全无关，塞在 {@link GraphRagService} 私有方法里只能靠跑一次问答去观察。
 */
final class PromptHistory {

    private PromptHistory() {
    }

    /**
     * 渲染【对话历史】小节。
     *
     * @return 形如「【对话历史】…\n用户：…\n助手：…\n」的文本；没有历史时返回空串
     */
    static String render(List<ChatTurn> turns, int maxTurns, int questionMax, int answerMax) {
        if (turns == null || turns.isEmpty() || maxTurns <= 0) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【对话历史】（仅用于理解指代和追问；事实仍以图谱链路与笔记原文为准）\n");

        // 只取最近 maxTurns 轮：更早的轮次对本轮几乎没有信息量，纯占 token
        List<ChatTurn> recent = turns.size() > maxTurns
                ? turns.subList(turns.size() - maxTurns, turns.size())
                : turns;

        for (ChatTurn turn : recent) {
            sb.append("用户：").append(oneLine(turn.question(), questionMax)).append('\n');
            sb.append("助手：").append(oneLine(turn.answer(), answerMax)).append('\n');
        }
        return sb.toString();
    }

    /** 压成单行并截断：历史答案里的换行/空白会把 Prompt 的结构搅乱 */
    static String oneLine(String text, int max) {
        if (text == null) {
            return "";
        }
        String one = text.replaceAll("\\s+", " ").trim();
        if (max <= 0) {
            return one;
        }
        return one.length() > max ? one.substring(0, max) + "…" : one;
    }
}
