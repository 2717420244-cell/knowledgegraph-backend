package com.pkq.knowledgegraph.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ChatRequest;
import com.pkq.knowledgegraph.model.dto.RenameConversationRequest;
import com.pkq.knowledgegraph.model.vo.ChatHistoryVO;
import com.pkq.knowledgegraph.model.vo.BaselineAnswerVO;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.ChatTurn;
import com.pkq.knowledgegraph.model.vo.ConversationVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.AnswerStreamSink;
import com.pkq.knowledgegraph.service.BaselineRagService;
import com.pkq.knowledgegraph.service.ChatHistoryService;
import com.pkq.knowledgegraph.service.GraphRagService;
import com.pkq.knowledgegraph.service.RateLimitService;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

@Slf4j
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final GraphRagService graphRagService;
    private final ChatHistoryService chatHistoryService;
    private final RateLimitService rateLimitService;
    private final ObjectMapper objectMapper;
    private final BaselineRagService baselineRagService;

    /** 问答的流式输出专用线程池；按名字注入，避免和 Spring Boot 的 applicationTaskExecutor 撞类型 */
    @Resource(name = "chatStreamExecutor")
    private ThreadPoolTaskExecutor chatStreamExecutor;

    /** 单次流的存活时间：模型慢时要留够，客户端断开由 onError 回收 */
    private static final long STREAM_TIMEOUT_MS = 180_000L;

    /**
     * 知识图谱问答。
     * POST /api/chat  Body: {"question": "RAG 和微调有什么区别？", "conversationId": 12}
     *
     * <p>conversationId 为空表示开一个新会话，回答里会带回新建的会话 id。
     */
    @PostMapping
    public Result<ChatResponse> chat(@Valid @RequestBody ChatRequest request) {
        Long userId = getCurrentUserId();

        // 限流放在最前面：每次问答至少两次大模型调用（实体识别 + 生成），被连点最费钱
        rateLimitService.check("chat", userId, RateLimitService.CHAT_PER_MINUTE);

        // 会话归属在大模型调用之前校验：传了别人的/已删除的 id 就直接 404，不白花一次调用
        if (request.getConversationId() != null) {
            chatHistoryService.assertOwned(userId, request.getConversationId());
        }

        long startedAt = System.currentTimeMillis();

        // 多轮对话：把同一会话最近几轮问答带给模型。
        // 追问（"那它的缺点呢"）本身没有实体，不带上文就检索不到、只能拒答。
        List<ChatTurn> history = request.getConversationId() == null
                ? List.of()
                : chatHistoryService.recentTurns(userId, request.getConversationId(), GraphRagService.HISTORY_TURNS);

        ChatResponse response = graphRagService.answer(userId, request.getQuestion(), history);

        // 存历史是「顺手记一笔」，失败了也不能让用户拿不到答案
        Long conversationId = request.getConversationId();
        try {
            conversationId = chatHistoryService.record(userId, request.getConversationId(),
                    request.getQuestion(), response, System.currentTimeMillis() - startedAt);
        } catch (RuntimeException e) {
            log.warn("问答历史保存失败, userId={}, err={}", userId, e.getMessage());
        }
        response.setConversationId(conversationId);
        return Result.ok(response);
    }

    /**
     * 朴素文本 RAG 基线（对照组 B2）与裸模型基线（对照组 B1），只服务于实验，不是产品功能。
     * POST /api/chat/baseline?mode=vector|llm  Body: {"question": "…"}
     *
     * <p>B2 与 /api/chat（B3）的差别只有一个：不经过知识图谱，只做「切块 + 向量召回 + 生成」；
     * B1（mode=llm）连笔记也不给，代表"直接问大模型"。三组的分差才能分别归因到
     * 「有没有你的笔记」和「笔记有没有被结构组织」上。不写历史、不做多轮，保持朴素才公平。</p>
     */
    @PostMapping("/baseline")
    public Result<BaselineAnswerVO> baseline(@Valid @RequestBody ChatRequest request,
                                             @RequestParam(name = "mode", defaultValue = BaselineRagService.MODE_VECTOR)
                                             String mode) {
        Long userId = getCurrentUserId();
        // 同样是一次大模型调用，共用问答的限流额度
        rateLimitService.check("chat", userId, RateLimitService.CHAT_PER_MINUTE);
        return Result.ok(baselineRagService.answer(userId, request.getQuestion(), mode));
    }

    /**
     * 知识图谱问答（流式）。
     * POST /api/chat/stream  Body 与 /api/chat 完全一致，响应是 text/event-stream。
     *
     * <pre>
     * event: meta   {"paths":[…],"chains":[…],"sources":[…],"hitEntities":[…],"hasEvidence":true,"usedHistory":false}
     * event: delta  {"t":"Harness"}                    ← 逐片段推送，可能含换行
     * event: done   {"conversationId":12,"elapsedMs":3012}
     * event: error  {"msg":"…"}
     * </pre>
     *
     * <p>限流、会话归属、读历史三件事都留在**同步段**：它们在进入流之前抛出
     * {@link BusinessException}，由全局异常处理器返回标准的 {@code {code,msg}} JSON。
     * 一旦开始推流，响应体就不能再改，错误只能夹在事件里 —— 前端处理起来要难得多。</p>
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody ChatRequest request) {
        Long userId = getCurrentUserId();

        rateLimitService.check("chat", userId, RateLimitService.CHAT_PER_MINUTE);
        if (request.getConversationId() != null) {
            chatHistoryService.assertOwned(userId, request.getConversationId());
        }
        // 历史在同步段读出来：SecurityContext 是 ThreadLocal，跨到工作线程就没了，
        // 所以 userId 和 history 都必须在这里取好，按值传进去
        List<ChatTurn> history = request.getConversationId() == null
                ? List.of()
                : chatHistoryService.recentTurns(userId, request.getConversationId(), GraphRagService.HISTORY_TURNS);

        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> emitter.complete());

        try {
            chatStreamExecutor.execute(() -> runStream(userId, request, history, emitter));
        } catch (RejectedExecutionException e) {
            // 线程池满：明确回 429，而不是让请求悬着直到超时
            throw new BusinessException(429, "当前问答请求过多，请稍后再试");
        }
        return emitter;
    }

    /** 流式问答的工作线程体：把 Service 的事件翻译成 SSE 事件 */
    private void runStream(Long userId, ChatRequest request, List<ChatTurn> history, SseEmitter emitter) {
        AnswerStreamSink sink = new AnswerStreamSink() {
            @Override
            public void meta(ChatResponse response) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("paths", response.getPaths());
                payload.put("chains", response.getChains());
                payload.put("sources", response.getSources());
                payload.put("hitEntities", response.getHitEntities());
                payload.put("hasEvidence", response.isHasEvidence());
                payload.put("evidenceLevel", response.getEvidenceLevel());
                payload.put("usedHistory", response.isUsedHistory());
                push(emitter, "meta", payload);
            }

            @Override
            public void delta(String token) {
                push(emitter, "delta", Map.of("t", token));
            }

            @Override
            public void done(ChatResponse response, long elapsedMs) {
                Long conversationId = request.getConversationId();
                // 落库放在 done：只有生成完整结束的答案才值得存，
                // 中途断开的半截答案存进去，下次续聊会被当成事实带进 Prompt
                try {
                    conversationId = chatHistoryService.record(userId, conversationId,
                            request.getQuestion(), response, elapsedMs);
                } catch (RuntimeException e) {
                    log.warn("问答历史保存失败, userId={}, err={}", userId, e.getMessage());
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("conversationId", conversationId);
                payload.put("elapsedMs", elapsedMs);
                push(emitter, "done", payload);
                emitter.complete();
            }

            @Override
            public void error(Throwable error) {
                push(emitter, "error", Map.of("msg", "生成失败：" + safeMessage(error)));
                emitter.complete();
            }
        };

        try {
            graphRagService.answerStream(userId, request.getQuestion(), history, sink);
        } catch (RuntimeException e) {
            log.warn("流式问答失败, userId={}, err={}", userId, e.getMessage());
            sink.error(e);
        }
    }

    private void push(SseEmitter emitter, String event, Object payload) {
        try {
            emitter.send(SseEmitter.event()
                    .name(event)
                    .data(objectMapper.writeValueAsString(payload), MediaType.TEXT_PLAIN));
        } catch (Exception e) {
            // 客户端关页面/取消请求会在这里抛 IOException：流已经没人接了，记 debug 即可
            log.debug("SSE 推送失败，客户端可能已断开: {}", e.getMessage());
        }
    }

    private String safeMessage(Throwable error) {
        String msg = error.getMessage();
        return msg == null || msg.isBlank() ? error.getClass().getSimpleName() : msg;
    }

    /**
     * 我的会话列表，按最近活跃倒序（最多 50 个）。
     * GET /api/chat/conversations
     */
    @GetMapping("/conversations")
    public Result<List<ConversationVO>> conversations() {
        return Result.ok(chatHistoryService.listConversations(getCurrentUserId()));
    }

    /**
     * 某个会话里的全部问答，按时间正序。
     * GET /api/chat/conversations/{id}
     */
    @GetMapping("/conversations/{id}")
    public Result<List<ChatHistoryVO>> conversationMessages(@PathVariable Long id) {
        return Result.ok(chatHistoryService.messages(getCurrentUserId(), id));
    }

    /**
     * 重命名会话。
     * PATCH /api/chat/conversations/{id}  Body: {"title": "RAG 与微调"}
     */
    @PatchMapping("/conversations/{id}")
    public Result<Void> renameConversation(@PathVariable Long id,
                                           @Valid @RequestBody RenameConversationRequest request) {
        chatHistoryService.rename(getCurrentUserId(), id, request.getTitle());
        return Result.ok();
    }

    /**
     * 删除会话（连同它下面的消息）。
     * DELETE /api/chat/conversations/{id}
     */
    @DeleteMapping("/conversations/{id}")
    public Result<Void> deleteConversation(@PathVariable Long id) {
        chatHistoryService.delete(getCurrentUserId(), id);
        return Result.ok();
    }

    /**
     * 最近 N 条问答历史（默认 10 条，最多 50），跨会话。
     * GET /api/chat/history?limit=10
     */
    @GetMapping("/history")
    public Result<List<ChatHistoryVO>> history(@RequestParam(defaultValue = "10") int limit) {
        return Result.ok(chatHistoryService.history(getCurrentUserId(), limit));
    }

    /**
     * 清空自己的全部会话与消息。
     * DELETE /api/chat/history
     */
    @DeleteMapping("/history")
    public Result<Void> clearHistory() {
        chatHistoryService.clear(getCurrentUserId());
        return Result.ok();
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
