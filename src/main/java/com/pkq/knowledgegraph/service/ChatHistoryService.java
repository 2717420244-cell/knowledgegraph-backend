package com.pkq.knowledgegraph.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.ConversationMapper;
import com.pkq.knowledgegraph.mapper.MessageMapper;
import com.pkq.knowledgegraph.model.dto.EvidenceSnapshot;
import com.pkq.knowledgegraph.model.entity.Conversation;
import com.pkq.knowledgegraph.model.entity.Message;
import com.pkq.knowledgegraph.model.vo.ChatHistoryVO;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.ChatTurn;
import com.pkq.knowledgegraph.model.vo.ConversationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答会话与历史。
 *
 * <p>落库结构：conversation 1 — N message，一问一答两行。
 * AI 那行同时是查询日志：命中实体、引用笔记、是否拒答、耗时。
 *
 * <p>会话的创建是「懒」的：前端点「新对话」只清空本地状态，
 * 第一次提问（不传 conversationId）时后端才建会话，标题取问题前 20 字。
 * 这样列表里不会堆满点了又没问的空会话。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatHistoryService {

    private static final String ROLE_USER = "user";
    private static final String ROLE_AI = "ai";
    /** 跨会话「最近问答」的条数上限 */
    private static final int MAX_LIMIT = 50;
    /** 会话列表最多返回多少个 */
    private static final int MAX_CONVERSATIONS = 50;
    /** 单个会话最多加载多少行消息（一问一答两行，即 200 轮） */
    private static final int MAX_MESSAGES = 400;
    /** 自动生成的标题最长多少字 */
    private static final int TITLE_MAX = 20;
    private static final String DEFAULT_TITLE = "新对话";

    private final ConversationMapper conversationMapper;
    private final MessageMapper messageMapper;
    private final ObjectMapper objectMapper;

    // ==================== 写入 ====================

    /**
     * 记录一次问答。调用方应包一层 try/catch —— 存历史失败不该让用户拿不到答案。
     *
     * @return 这次问答落在的会话 id
     */
    public Long record(Long userId, Long conversationId, String question,
                       ChatResponse response, long latencyMs) {
        Conversation conversation = resolveConversation(userId, conversationId, question);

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

        log.info("问答历史已保存, userId={}, conversationId={}, hasEvidence={}, latency={}ms",
                userId, conversation.getId(), response.isHasEvidence(), latencyMs);
        return conversation.getId();
    }

    /**
     * 校验会话属于当前用户。放在调大模型之前调用：
     * 传了一个不存在/不属于自己的 id 时直接 404，不用白花一次 LLM 调用。
     */
    public void assertOwned(Long userId, Long conversationId) {
        requireOwnedConversation(userId, conversationId);
    }

    public void rename(Long userId, Long conversationId, String title) {
        Conversation conversation = requireOwnedConversation(userId, conversationId);
        String cleaned = title == null ? "" : title.trim();
        if (cleaned.isEmpty()) {
            throw new BusinessException(400, "会话标题不能为空");
        }
        conversation.setTitle(cleaned.length() > 128 ? cleaned.substring(0, 128) : cleaned);
        conversationMapper.updateById(conversation);
    }

    public void delete(Long userId, Long conversationId) {
        Conversation conversation = requireOwnedConversation(userId, conversationId);
        messageMapper.delete(new LambdaQueryWrapper<Message>()
                .eq(Message::getUserId, userId)
                .eq(Message::getConversationId, conversation.getId()));
        conversationMapper.deleteById(conversation.getId());
        log.info("删除会话, userId={}, conversationId={}", userId, conversationId);
    }

    public void clear(Long userId) {
        int messages = messageMapper.delete(
                new LambdaQueryWrapper<Message>().eq(Message::getUserId, userId));
        int conversations = conversationMapper.delete(
                new LambdaQueryWrapper<Conversation>().eq(Conversation::getUserId, userId));
        log.info("清空问答历史, userId={}, messages={}, conversations={}", userId, messages, conversations);
    }

    // ==================== 读取 ====================

    /** 会话列表，按最近活跃倒序。 */
    public List<ConversationVO> listConversations(Long userId) {
        List<Conversation> rows = conversationMapper.selectList(
                new LambdaQueryWrapper<Conversation>()
                        .eq(Conversation::getUserId, userId)
                        .orderByDesc(Conversation::getUpdatedAt)
                        .orderByDesc(Conversation::getId)
                        .last("LIMIT " + MAX_CONVERSATIONS));
        if (rows.isEmpty()) {
            return List.of();
        }

        Map<Long, Long> counts = countMessages(userId, rows.stream().map(Conversation::getId).toList());
        List<ConversationVO> result = new ArrayList<>(rows.size());
        for (Conversation row : rows) {
            ConversationVO vo = new ConversationVO();
            vo.setId(row.getId());
            vo.setTitle(row.getTitle());
            vo.setUpdatedAt(row.getUpdatedAt());
            vo.setMessageCount(counts.getOrDefault(row.getId(), 0L));
            result.add(vo);
        }
        return result;
    }

    /** 单个会话里的全部问答，按时间正序。 */
    public List<ChatHistoryVO> messages(Long userId, Long conversationId) {
        requireOwnedConversation(userId, conversationId);
        List<Message> rows = messageMapper.selectList(
                new LambdaQueryWrapper<Message>()
                        .eq(Message::getUserId, userId)
                        .eq(Message::getConversationId, conversationId)
                        .orderByAsc(Message::getId)
                        .last("LIMIT " + MAX_MESSAGES));
        return pair(rows);
    }

    /**
     * 跨会话的最近 N 问 N 答，按时间正序返回。
     * 老的「最近历史」接口还在用，保留；前端会话模式改走 messages。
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
        return pair(rows);
    }

    /**
     * 取某个会话最近 N 轮问答，按时间正序，用于把上文喂给模型（多轮对话）。
     *
     * <p>只给文字，不带依据快照：问题里常有「它的缺点呢」这种依赖上文的指代，
     * 模型需要的是前一轮问了什么、答了什么，不需要当时的链路和来源。
     *
     * @param maxTurns 最多取几轮；&lt;= 0 或没传会话 id 时返回空列表
     */
    public List<ChatTurn> recentTurns(Long userId, Long conversationId, int maxTurns) {
        if (conversationId == null || maxTurns <= 0) {
            return List.of();
        }
        requireOwnedConversation(userId, conversationId);

        // 一问一答两行，倒序取最新的再翻回正序；LIMIT 取 2 倍，落单的提问由 pair 丢弃
        List<Message> rows = messageMapper.selectList(
                new LambdaQueryWrapper<Message>()
                        .eq(Message::getUserId, userId)
                        .eq(Message::getConversationId, conversationId)
                        .orderByDesc(Message::getId)
                        .last("LIMIT " + (maxTurns * 2)));
        Collections.reverse(rows);

        return pair(rows).stream()
                .map(vo -> new ChatTurn(vo.getQuestion(), vo.getAnswer()))
                .limit(maxTurns)
                .toList();
    }

    // ==================== 私有方法 ====================

    private Map<Long, Long> countMessages(Long userId, List<Long> conversationIds) {
        Map<Long, Long> counts = new HashMap<>();
        for (Map<String, Object> row : messageMapper.countByConversations(userId, conversationIds)) {
            // Map 的 key 就是结果集列名，理论上别名能对上；不同 MySQL/驱动组合偶尔会带下划线，
            // 这里大小写和下划线都兼容一下，省得线上列表永远显示 0 条
            Object id = pickColumn(row, "conversationId", "conversation_id");
            Object cnt = pickColumn(row, "cnt");
            if (id == null || cnt == null) {
                continue;
            }
            counts.put(Long.valueOf(String.valueOf(id)), Long.valueOf(String.valueOf(cnt)));
        }
        return counts;
    }

    private Object pickColumn(Map<String, Object> row, String... names) {
        for (String name : names) {
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private Conversation resolveConversation(Long userId, Long conversationId, String question) {
        if (conversationId != null) {
            return requireOwnedConversation(userId, conversationId);
        }
        Conversation created = new Conversation();
        created.setUserId(userId);
        created.setTitle(buildTitle(question));
        conversationMapper.insert(created);
        return created;
    }

    private Conversation requireOwnedConversation(Long userId, Long conversationId) {
        if (conversationId == null) {
            throw new BusinessException(400, "缺少会话 id");
        }
        Conversation conversation = conversationMapper.selectOne(
                new LambdaQueryWrapper<Conversation>()
                        .eq(Conversation::getId, conversationId)
                        .eq(Conversation::getUserId, userId));
        if (conversation == null) {
            throw new BusinessException(404, "会话不存在或已删除");
        }
        return conversation;
    }

    /** 标题取问题的第一行前 20 字，够列表辨认即可 */
    private String buildTitle(String question) {
        if (question == null || question.isBlank()) {
            return DEFAULT_TITLE;
        }
        String oneLine = question.replaceAll("\\s+", " ").trim();
        return oneLine.length() > TITLE_MAX
                ? oneLine.substring(0, TITLE_MAX) + "…"
                : oneLine;
    }

    /** 把「一问一答」两行配成一条记录，落单的提问（问答失败）丢弃 */
    private List<ChatHistoryVO> pair(List<Message> rows) {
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
            vo.setEvidenceLevel(snapshot.getEvidenceLevel());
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
