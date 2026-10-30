package com.pkq.knowledgegraph.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.mapper.ConversationMapper;
import com.pkq.knowledgegraph.mapper.MessageMapper;
import com.pkq.knowledgegraph.model.dto.EvidenceSnapshot;
import com.pkq.knowledgegraph.model.entity.Conversation;
import com.pkq.knowledgegraph.model.entity.Message;
import com.pkq.knowledgegraph.model.vo.ChatHistoryVO;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 问答历史与查询日志。
 *
 * 落库结构：conversation 1 — N message，一问一答两行。
 * AI 那行同时是查询日志：命中实体、引用笔记、是否拒答、耗时。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatHistoryService {

    private static final String ROLE_USER = "user";
    private static final String ROLE_AI = "ai";
    private static final int MAX_LIMIT = 50;

    private final ConversationMapper conversationMapper;
    private final MessageMapper messageMapper;
    private final ObjectMapper objectMapper;

    /**
     * 记录一次问答。调用方应包一层 try/catch —— 存历史失败不该让用户拿不到答案。
     */
    public void record(Long userId, String question, ChatResponse response, long latencyMs) {
        Conversation conversation = getOrCreateConversation(userId);

        Message asked = new Message();
        asked.setConversationId(conversation.getId());
        asked.setUserId(userId);
        asked.setRole(ROLE_USER);
        asked.setContent(question);
        messageMapper.insert(asked);

        Message answered = new Message();
        answered.setConversationId(conversation.getId());
        answered.setUserId(userId);
        answered.setRole(ROLE_AI);
        answered.setContent(response.getAnswer());
        answered.setSourcesJson(toJson(EvidenceSnapshot.from(response)));
        answered.setHasEvidence(response.isHasEvidence());
        answered.setLatencyMs((int) Math.min(latencyMs, 3_600_000L));
        messageMapper.insert(answered);

        // 触发 updated_at 自动填充，让「最新会话」排序反映最近活跃
        conversationMapper.updateById(conversation);

        log.info("问答历史已保存, userId={}, hasEvidence={}, latency={}ms",
                userId, response.isHasEvidence(), latencyMs);
    }

    /**
     * 最近 N 问 N 答，按时间正序返回（前端直接按顺序渲染）。
     */
    public List<ChatHistoryVO> history(Long userId, int limit) {
        int size = limit <= 0 ? 10 : Math.min(limit, MAX_LIMIT);

        // 一问一答两行，所以取 2 倍；倒序取最新，再翻回正序
        List<Message> rows = messageMapper.selectList(
                new LambdaQueryWrapper<Message>()
                        .eq(Message::getUserId, userId)
                        .orderByDesc(Message::getId)
                        .last("LIMIT " + (size * 2)));
        Collections.reverse(rows);

        List<ChatHistoryVO> result = new ArrayList<>();
        String pendingQuestion = null;
        for (Message row : rows) {
            if (ROLE_USER.equals(row.getRole())) {
                pendingQuestion = row.getContent();
            } else if (ROLE_AI.equals(row.getRole()) && pendingQuestion != null) {
                result.add(toVO(row, pendingQuestion));
                pendingQuestion = null;
            }
        }
        return result;
    }

    public void clear(Long userId) {
        int deleted = messageMapper.delete(
                new LambdaQueryWrapper<Message>().eq(Message::getUserId, userId));
        log.info("清空问答历史, userId={}, rows={}", userId, deleted);
    }

    // ==================== 私有方法 ====================

    private Conversation getOrCreateConversation(Long userId) {
        Conversation latest = conversationMapper.selectOne(
                new LambdaQueryWrapper<Conversation>()
                        .eq(Conversation::getUserId, userId)
                        .orderByDesc(Conversation::getUpdatedAt)
                        .last("LIMIT 1"));
        if (latest != null) {
            return latest;
        }
        Conversation created = new Conversation();
        created.setUserId(userId);
        created.setTitle("我的问答");
        conversationMapper.insert(created);
        return created;
    }

    private ChatHistoryVO toVO(Message ai, String question) {
        ChatHistoryVO vo = new ChatHistoryVO();
        vo.setId(ai.getId());
        vo.setQuestion(question);
        vo.setAnswer(ai.getContent());
        vo.setLatencyMs(ai.getLatencyMs());
        vo.setCreatedAt(ai.getCreatedAt());
        vo.setHasEvidence(ai.getHasEvidence() == null || ai.getHasEvidence());

        EvidenceSnapshot snapshot = fromJson(ai.getSourcesJson());
        if (snapshot != null) {
            vo.setPaths(snapshot.getPaths());
            vo.setChains(snapshot.getChains());
            vo.setSources(snapshot.getSources());
            vo.setHitEntities(snapshot.getHitEntities());
            vo.setHasEvidence(snapshot.isHasEvidence());
        }
        return vo;
    }

    private String toJson(EvidenceSnapshot snapshot) {
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            // 依据快照存不下来不影响答案本身，记日志即可
            log.warn("依据快照序列化失败: {}", e.getMessage());
            return null;
        }
    }

    private EvidenceSnapshot fromJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, EvidenceSnapshot.class);
        } catch (Exception e) {
            log.warn("依据快照反序列化失败: {}", e.getMessage());
            return null;
        }
    }
}
