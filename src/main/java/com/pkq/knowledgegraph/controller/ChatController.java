package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ChatRequest;
import com.pkq.knowledgegraph.model.dto.RenameConversationRequest;
import com.pkq.knowledgegraph.model.vo.ChatHistoryVO;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.ChatTurn;
import com.pkq.knowledgegraph.model.vo.ConversationVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.ChatHistoryService;
import com.pkq.knowledgegraph.service.GraphRagService;
import com.pkq.knowledgegraph.service.RateLimitService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final GraphRagService graphRagService;
    private final ChatHistoryService chatHistoryService;
    private final RateLimitService rateLimitService;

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
