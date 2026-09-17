package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.LlmExtractionService;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import com.pkq.knowledgegraph.service.NoteService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/notes")
@RequiredArgsConstructor
public class ParseController {

    private final NoteService noteService;
    private final LlmExtractionService llmExtractionService;
    private final Neo4jGraphService neo4jGraphService;

    /**
     * 触发笔记解析：抽取实体关系写入 Neo4j。
     * POST /api/notes/{id}/parse
     */
    @PostMapping("/{id}/parse")
    public Result<ParseResultVO> parse(@PathVariable Long id) {
        Long userId = getCurrentUserId();

        // 1. 取笔记（内部会校验归属）
        NoteVO note = noteService.getById(id, userId);

        // 2. 调大模型抽取
        ExtractionResult extraction = llmExtractionService.extract(note.getContent());

        // 3. 写入 Neo4j
        int edgeCount = neo4jGraphService.saveGraph(id, note.getTitle(), extraction);

        // 4. 更新笔记状态
        noteService.markParsed(id, userId);

        return Result.ok(ParseResultVO.of(id, extraction.getNodes().size(), edgeCount));
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}