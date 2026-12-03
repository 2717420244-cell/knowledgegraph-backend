package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.vo.BaselineAnswerVO;
import dev.langchain4j.model.chat.ChatLanguageModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 朴素文本 RAG 基线（对照组 B2）。
 *
 * <p>与主链路的唯一区别：**不经过知识图谱**。同样的笔记、同样的语言模型、
 * 同样的回答长度要求，只是把「图上的关系路径」换成「向量召回的原文片段」。
 * 这样两组之间的差异才能归因到「有没有结构」上。</p>
 *
 * <p>它不是产品功能，所以不接纠错、不做多轮、不做拒答阈值 —— 保持"朴素"，
 * 才是一个公平的对照。开题任务书第 8 项要求的正是这条基线。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BaselineRagService {

    /** 对照组也取 5 段：与主链路进 Prompt 的 8 条链路 + 2 段原文量级相当，避免"对照组信息更少"的不公平 */
    private static final int TOP_K = 5;
    private static final int MAX_CHARS_IN_PROMPT = 1200;
    private static final String NO_HIT_ANSWER = "没有在笔记中找到与问题相关的内容。";

    private final ChunkIndex chunkIndex;
    private final ChatLanguageModel chatLanguageModel;

    public BaselineAnswerVO answer(Long userId, String question) {
        List<ChunkIndex.Hit> hits = chunkIndex.search(userId, question, TOP_K);

        BaselineAnswerVO vo = new BaselineAnswerVO();
        vo.setMode("vector");
        vo.setHitCount(hits.size());
        for (ChunkIndex.Hit hit : hits) {
            BaselineAnswerVO.Hit item = new BaselineAnswerVO.Hit();
            item.setNoteId(hit.noteId());
            item.setNoteTitle(hit.noteTitle());
            item.setText(hit.text());
            item.setScore(Math.round(hit.score() * 1000) / 1000d);
            vo.getHits().add(item);
        }

        if (hits.isEmpty()) {
            vo.setAnswer(NO_HIT_ANSWER);
            return vo;
        }
        log.info("基线检索完成: 片段={}, 最高分={}", hits.size(), vo.getHits().get(0).getScore());
        vo.setAnswer(chatLanguageModel.generate(buildPrompt(question, hits)));
        return vo;
    }

    private String buildPrompt(String question, List<ChunkIndex.Hit> hits) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是笔记问答助手。下面是从用户的笔记中检索到的若干片段，请基于这些片段回答问题。\n\n");
        sb.append("【笔记片段】\n");
        int budget = MAX_CHARS_IN_PROMPT;
        int index = 1;
        for (ChunkIndex.Hit hit : hits) {
            if (budget <= 0) {
                break;
            }
            String text = hit.text();
            if (text.length() > budget) {
                text = text.substring(0, budget) + "…";
            }
            sb.append(index++).append(". 《").append(hit.noteTitle()).append("》\n")
                    .append(text).append("\n\n");
            budget -= text.length();
        }
        sb.append("【用户问题】\n").append(question).append("\n\n");
        sb.append("【回答要求】\n");
        sb.append("1. 只依据上面的片段作答，片段里没有的内容不要编造\n");
        sb.append("2. 如果片段不足以回答，直接说明缺少什么信息\n");
        sb.append("3. 回答控制在 300 字以内，条理清晰\n");
        return sb.toString();
    }
}
