package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ChatRequest;
import com.pkq.knowledgegraph.model.vo.ChatHistoryVO;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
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
     * POST /api/chat  Body: {"question": "RAG 和微调有什么区别？"}
     */
    @PostMapping
    public Result<ChatResponse> chat(@Valid @RequestBody ChatRequest request) {
        Long userId = getCurrentUserId();

        // 限流放在最前面：每次问答至少两次大模型调用（实体识别 + 生成），被连点最费钱
        rateLimitService.check("chat", userId, RateLimitService.CHAT_PER_MINUTE);

        long startedAt = System.currentTimeMillis();

        ChatResponse response = graphRagService.answer(userId, request.getQuestion());

        // 存历史是「顺手记一笔」，失败了也不能让用户拿不到答案
        try {
            chatHistoryService.record(userId, request.getQuestion(), response,
                    System.currentTimeMillis() - startedAt);
        } catch (RuntimeException e) {
            log.warn("问答历史保存失败, userId={}, err={}", userId, e.getMessage());
        }
        return Result.ok(response);
    }

    /**
     * 最近 N 条问答历史（默认 10 条，最多 50）。
     * GET /api/chat/history?limit=10
     */
    @GetMapping("/history")
    public Result<List<ChatHistoryVO>> history(@RequestParam(defaultValue = "10") int limit) {
        return Result.ok(chatHistoryService.history(getCurrentUserId(), limit));
    }

    /**
     * 清空自己的问答历史。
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
