package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.CorrectionFilter;
import com.pkq.knowledgegraph.service.EntityNormalizer;
import com.pkq.knowledgegraph.service.GraphCorrectionService;
import com.pkq.knowledgegraph.service.LlmExtractionService;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import com.pkq.knowledgegraph.service.NoteService;
import com.pkq.knowledgegraph.service.ParseCacheService;
import com.pkq.knowledgegraph.service.RateLimitService;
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
    private final RateLimitService rateLimitService;
    private final ParseCacheService parseCacheService;
    private final GraphCorrectionService graphCorrectionService;

    /**
     * 触发笔记解析：抽取实体关系写入 Neo4j。
     * POST /api/notes/{id}/parse
     */
    @PostMapping("/{id}/parse")
    public Result<ParseResultVO> parse(@PathVariable Long id) {
        Long userId = getCurrentUserId();

        // 0. 限流：解析一次要十几秒、每次都花钱，每分钟最多 5 次
        rateLimitService.check("parse", userId, RateLimitService.PARSE_PER_MINUTE);

        // 1. 取笔记（内部会校验归属）
        NoteVO note = noteService.getById(id, userId);

        // 2. 5 分钟内同一篇笔记、同样的正文解析过：直接返回上次结果，不再调模型。
        //    这是为了防连点，不是为了让用户改完笔记还能看到旧结果 —— 正文变了哈希就变，缓存不命中。
        ParseResultVO cached = parseCacheService.get(id, note.getContent());
        if (cached != null) {
            return Result.ok(cached);
        }

        // 3. 抢占「解析中」状态。抢不到说明另一个请求正在解析这篇笔记，
        //    直接拒绝，避免同一篇笔记被并发抽取、图谱写进两份结果
        if (!noteService.tryMarkParsing(id, userId)) {
            throw new BusinessException(409, "该笔记正在解析中，请稍候再试");
        }

        try {
            // 4. 调大模型抽取（带上 userId：抽取 Prompt 可以按用户自定义）
            //    顺序很关键：先抽取成功，再动旧图。
            //    如果先清图再抽取，LLM 超时/失败会把已有图谱清空却写不回新数据。
            ExtractionResult extraction = llmExtractionService.extract(userId, note.getContent());

            // 4.5 实体归一化：「RAG / RAG 技术 / 检索增强生成」写库前合并成一个节点，
            //     否则图谱里同一个概念会裂成好几个，边也连不上
            extraction = entityNormalizer.normalize(extraction);

            // 4.6 应用人工纠错登记（缺陷 F-10）：saveGraph 是 MERGE 语义，
            //     用户删过的边/点、改过的类型、合并过的实体都会被模型输出原样写回。
            //     登记表记录的是「用户表达过的意图」，优先于模型 ——
            //     删过的不再写入，合并过的重定向到目标名。
            extraction = CorrectionFilter.apply(
                    graphCorrectionService.loadFor(userId), extraction);

            // 5. 清掉上一次解析留下的痕迹（Document 的 CONTAINS 边 + 无人引用的孤儿实体）
            //    否则编辑过的笔记重解析后，旧实体会一直连着这篇笔记
            neo4jGraphService.clearNoteGraph(id, userId);

            // 6. 写入 Neo4j
            int edgeCount = neo4jGraphService.saveGraph(id, note.getTitle(), extraction, userId);

            // 7. 更新笔记状态
            noteService.markParsed(id, userId);

            ParseResultVO result = ParseResultVO.of(id, extraction.getNodes().size(), edgeCount);
            parseCacheService.put(id, note.getContent(), result);
            return Result.ok(result);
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