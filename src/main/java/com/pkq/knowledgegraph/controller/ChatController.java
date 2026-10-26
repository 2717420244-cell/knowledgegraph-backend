package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ChatRequest;
import com.pkq.knowledgegraph.model.vo.ChatResponse;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.service.GraphRagService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final GraphRagService graphRagService;

    /**
     * 知识图谱问答。
     * POST /api/chat  Body: {"question": "RAG 和微调有什么区别？"}
     */
    @PostMapping
    public Result<ChatResponse> chat(@Valid @RequestBody ChatRequest request) {
        return Result.ok(graphRagService.answer(request.getQuestion()));
    }
}