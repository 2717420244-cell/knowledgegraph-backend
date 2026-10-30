package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.vo.PromptConfigVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.ExtractionPromptService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/prompt")
@RequiredArgsConstructor
public class PromptController {

    private final ExtractionPromptService extractionPromptService;

    /**
     * 读取当前用户生效的抽取 Prompt。
     * GET /api/prompt/extraction
     */
    @GetMapping("/extraction")
    public Result<PromptConfigVO> get() {
        Long userId = getCurrentUserId();
        PromptConfigVO vo = new PromptConfigVO();
        vo.setContent(extractionPromptService.currentPrompt(userId));
        vo.setDefaultContent(ExtractionPromptService.DEFAULT_PROMPT);
        vo.setCustomized(extractionPromptService.isCustomized(userId));
        vo.setUpdatedAt(extractionPromptService.updatedAt(userId));
        return Result.ok(vo);
    }

    /**
     * 保存自定义 Prompt。
     * PUT /api/prompt/extraction  Body: {"content": "..."}
     */
    @PutMapping("/extraction")
    public Result<PromptConfigVO> save(@RequestBody PromptConfigVO request) {
        Long userId = getCurrentUserId();
        extractionPromptService.save(userId, request == null ? null : request.getContent());
        return get();
    }

    /**
     * 恢复内置默认 Prompt（删掉自定义那一行）。
     * DELETE /api/prompt/extraction
     */
    @DeleteMapping("/extraction")
    public Result<PromptConfigVO> reset() {
        extractionPromptService.reset(getCurrentUserId());
        return get();
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
