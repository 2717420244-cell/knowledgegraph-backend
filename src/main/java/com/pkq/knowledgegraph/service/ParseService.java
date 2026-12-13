package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.model.dto.ExtractionResult;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.ParseResultVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 单篇笔记的解析流水线。
 *
 * <p>顺序是：限流 → 命中缓存直接返回 → 抢占「解析中」→ 调模型抽取 → 实体归一化 →
 * 应用人工纠错登记 → 清旧图 → 写新图 → 标记 parsed。任何一步失败都把状态放回 draft。
 *
 * <p>为什么从 ParseController 抽出来：解析现在有两条入口——用户手动点「解析」，以及
 * 导入/编辑之后由 {@link ParseQueueService} 在后台自动执行。两条路径必须共用同一段代码，
 * 否则「手动解析会应用纠错登记、自动解析不会」这类分叉迟早会发生（F-10 就是同类问题）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseService {

    private final NoteService noteService;
    private final LlmExtractionService llmExtractionService;
    private final Neo4jGraphService neo4jGraphService;
    private final EntityNormalizer entityNormalizer;
    private final RateLimitService rateLimitService;
    private final ParseCacheService parseCacheService;
    private final GraphCorrectionService graphCorrectionService;

    /**
     * 解析一篇笔记。
     *
     * <p>会消耗「每分钟 5 次」的解析配额：超限抛 {@link BusinessException}(429)。
     * 后台队列捕获 429 后自行退避重排，不会把错误抛给用户。
     *
     * @throws BusinessException 429 限流 / 409 已有另一条路径在解析 / 抽取或写图失败
     */
    public ParseResultVO parse(Long userId, Long noteId) {
        // 0. 限流：解析一次十几秒、每次都花钱，每分钟最多 5 次
        rateLimitService.check("parse", userId, RateLimitService.PARSE_PER_MINUTE);

        // 1. 取笔记（内部会校验归属）
        NoteVO note = noteService.getById(noteId, userId);

        // 2. 5 分钟内同一篇笔记、同样的正文解析过：直接返回上次结果，不再调模型。
        //    这是为了防连点，不是为了让用户改完笔记还能看到旧结果 —— 正文变了哈希就变，缓存不命中。
        ParseResultVO cached = parseCacheService.get(noteId, note.getContent());
        if (cached != null) {
            return cached;
        }

        // 3. 抢占「解析中」状态。抢不到说明另一个请求正在解析这篇笔记，
        //    直接拒绝，避免同一篇笔记被并发抽取、图谱写进两份结果
        if (!noteService.tryMarkParsing(noteId, userId)) {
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

            // 4.8 写库前再确认一次笔记还在。
            //     解析是异步的，抽取要 10~30 秒，这期间用户完全可能把笔记删掉；
            //     如果直接写下去，会留下一个 MySQL 里已经不存在、Neo4j 里还连着一堆概念的
            //     幽灵 Document（实测过：删掉正在解析的笔记，图谱会多出 4 个概念）。
            if (!noteService.exists(noteId, userId)) {
                log.info("笔记已删除，丢弃本次解析结果, noteId={}, userId={}", noteId, userId);
                throw new BusinessException(404, "笔记已删除，解析已取消");
            }

            // 5. 清掉上一次解析留下的痕迹（Document 的 CONTAINS 边 + 无人引用的孤儿实体）
            //    否则编辑过的笔记重解析后，旧实体会一直连着这篇笔记
            neo4jGraphService.clearNoteGraph(noteId, userId);

            // 6. 写入 Neo4j
            int edgeCount = neo4jGraphService.saveGraph(noteId, note.getTitle(), extraction, userId);

            // 7. 更新笔记状态
            noteService.markParsed(noteId, userId);

            ParseResultVO result = ParseResultVO.of(noteId, extraction.getNodes().size(), edgeCount);
            parseCacheService.put(noteId, note.getContent(), result);
            return result;
        } catch (RuntimeException e) {
            // 任何一步失败都要把状态放回 draft，否则这篇笔记会永远显示「解析中」。
            // 限流（429）不算失败：队列会退避重排，写进 parse_error 只会让界面闪一下「失败」。
            boolean rateLimited = e instanceof BusinessException be && be.getCode() == 429;
            noteService.markParseFailed(noteId, userId, rateLimited ? null : e.getMessage());
            throw e;
        }
    }
}
