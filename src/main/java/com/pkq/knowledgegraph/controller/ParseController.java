package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.ParseService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes")
@RequiredArgsConstructor
public class ParseController {

    private final ParseService parseService;

    /**
     * 触发笔记解析：抽取实体关系写入 Neo4j。
     * POST /api/notes/{id}/parse
     *
     * <p>导入/编辑之后解析已经由 {@link com.pkq.knowledgegraph.service.ParseQueueService}
     * 在后台自动执行，这个接口留给「重解析」「解析失败后重试」两种手动场景。
     * 两处共用 {@link ParseService}，保证手动与自动走同一条流水线。
     */
    @PostMapping("/{id}/parse")
    public Result<ParseResultVO> parse(@PathVariable Long id) {
        Long userId = getCurrentUserId();
        return Result.ok(parseService.parse(userId, id));
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
