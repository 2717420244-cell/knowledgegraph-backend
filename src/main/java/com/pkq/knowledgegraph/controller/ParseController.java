package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.EntityNormalizer;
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
    private final EntityNormalizer entityNormalizer;

    /**
     * 触发笔记解析：抽取实体关系写入 Neo4j。
     * POST /api/notes/{id}/parse
     */
    @PostMapping("/{id}/parse")
    public Result<ParseResultVO> parse(@PathVariable Long id) {
        Long userId = getCurrentUserId();

        // 1. 取笔记（内部会校验归属）
        NoteVO note = noteService.getById(id, userId);

        // 2. 抢占「解析中」状态。抢不到说明另一个请求正在解析这篇笔记，
        //    直接拒绝，避免同一篇笔记被并发抽取、图谱写进两份结果
        if (!noteService.tryMarkParsing(id, userId)) {
            throw new BusinessException(409, "该笔记正在解析中，请稍候再试");
        }

        try {
            // 3. 调大模型抽取
            //    顺序很关键：先抽取成功，再动旧图。
            //    如果先清图再抽取，LLM 超时/失败会把已有图谱清空却写不回新数据。
            ExtractionResult extraction = llmExtractionService.extract(note.getContent());

            // 3.5 实体归一化：「RAG / RAG 技术 / 检索增强生成」写库前合并成一个节点，
            //     否则图谱里同一个概念会裂成好几个，边也连不上
            extraction = entityNormalizer.normalize(extraction);

            // 4. 清掉上一次解析留下的痕迹（Document 的 CONTAINS 边 + 无人引用的孤儿实体）
            //    否则编辑过的笔记重解析后，旧实体会一直连着这篇笔记
            neo4jGraphService.clearNoteGraph(id);

            // 5. 写入 Neo4j
            int edgeCount = neo4jGraphService.saveGraph(id, note.getTitle(), extraction);

            // 6. 更新笔记状态
            noteService.markParsed(id, userId);

            return Result.ok(ParseResultVO.of(id, extraction.getNodes().size(), edgeCount));
        } catch (RuntimeException e) {
            // 任何一步失败都要把状态放回 draft，否则这篇笔记会永远显示「解析中」
            noteService.markParseFailed(id, userId);
            throw e;
        }
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}