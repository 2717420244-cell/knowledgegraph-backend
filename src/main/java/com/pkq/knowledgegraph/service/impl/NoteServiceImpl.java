package com.pkq.knowledgegraph.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.NoteMapper;
import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.dto.UpdateNoteRequest;
import com.pkq.knowledgegraph.model.entity.Note;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.service.NoteService;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import com.pkq.knowledgegraph.service.ChunkIndex;
import com.pkq.knowledgegraph.service.ContentHash;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class NoteServiceImpl implements NoteService {

    private final NoteMapper noteMapper;
    private final Neo4jGraphService neo4jGraphService;
    private final ChunkIndex chunkIndex;

    // ==================== 创建 ====================

    @Override
    @Transactional
    public NoteVO create(CreateNoteRequest request, Long userId) {
        Note note = new Note();
        note.setUserId(userId);
        note.setTitle(request.getTitle());
        note.setContent(request.getContent());
        note.setSourceUrl(request.getSourceUrl());
        note.setFileType(request.getFileType() == null ? "markdown" : request.getFileType());
        note.setStatus("draft");
        note.setContentHash(ContentHash.of(request.getContent()));

        noteMapper.insert(note);
        log.info("笔记创建成功, id={}, userId={}", note.getId(), userId);
        return NoteVO.from(note);
    }

    @Override
    public NoteVO findByContentHash(Long userId, String contentHash) {
        if (contentHash == null || contentHash.isBlank()) {
            return null;
        }
        Note note = noteMapper.selectByContentHash(userId, contentHash);
        return note == null ? null : NoteVO.from(note);
    }

    // ==================== 更新 ====================

    @Override
    @Transactional
    public NoteVO update(Long noteId, UpdateNoteRequest request, Long userId) {
        Note note = getOwnNote(noteId, userId);   // 先确认是自己的笔记

        // 解析中编辑会与「抽取 → 清旧图 → 写新图」竞争，可能产出半新半旧的图，先挡住。
        // 与 delete 一样保留 5 分钟新鲜度判断：卡死的 parsing 不能永久锁住编辑。
        if ("parsing".equals(note.getStatus()) && note.getUpdatedAt() != null
                && note.getUpdatedAt().isAfter(LocalDateTime.now().minusMinutes(5))) {
            throw new BusinessException(409, "笔记正在解析中，等解析结束后再编辑");
        }

        // 前端整表单提交（title、content 每次都带上），必须逐字段比较真实差异：
        // 否则「点一次保存就清一次图」，改个标点都会把整篇笔记的图谱打掉。
        boolean contentChanged = request.getContent() != null
                && !Objects.equals(request.getContent(), note.getContent());
        boolean titleChanged = request.getTitle() != null
                && !Objects.equals(request.getTitle(), note.getTitle());

        if (request.getTitle() != null) {
            note.setTitle(request.getTitle());
        }
        if (request.getContent() != null) {
            note.setContent(request.getContent());
        }

        // F-09 修复：正文改了，旧图谱就是「过期但看起来有效」的数据，问答会拿它当依据。
        // 状态退回 draft，让「未解析」这个既有语义把「需要重新解析」传达给用户。
        if ("parsed".equals(note.getStatus())) {
            if (contentChanged) {
                // 先清图再写库（同 delete 的顺序）：Neo4j 不在 MySQL 事务内，
                // 清图失败则 MySQL 未动、可重试；MySQL 失败则图已清、重解析即可恢复，无不可逆损失。
                neo4jGraphService.clearNoteGraph(noteId, userId);
                note.setStatus("draft");
                // 向量索引与图谱同源：正文变了，旧片段就是「过期但看起来有效」的数据，
                // 留着会让语义召回答出改之前的原文（与 F-09 是同一类问题）
                chunkIndex.invalidate(userId);
                log.info("正文变更，笔记图谱已失效, id={}", noteId);
            } else if (titleChanged) {
                // 只改标题：关系仍然有效，只同步图谱里的 Document 标题，不触发重解析、不花 LLM。
                neo4jGraphService.updateNoteTitle(noteId, userId, note.getTitle());
            }
        }

        noteMapper.updateById(note);
        log.info("笔记更新成功, id={}, contentChanged={}, titleChanged={}", noteId, contentChanged, titleChanged);
        return NoteVO.from(note);
    }

    // ==================== 删除 ====================

    /**
     * 删除笔记 = MySQL 行删除 + Neo4j 图谱级联清理。
     *
     * 顺序：先清 Neo4j，再删 MySQL。
     * 两个库之间没有跨库事务，失败场景分析：
     * - Neo4j 清理失败 → 抛异常，MySQL 未动，用户可重试（安全）；
     * - Neo4j 已清、MySQL 删除失败 → 事务回滚，笔记还在，
     *   图谱数据丢了但可以重新解析恢复（无不可逆损失）。
     * 反过来先删 MySQL 的话，一旦清理失败就退回「图谱残留删不掉」的老 bug。
     */
    @Override
    @Transactional
    public void delete(Long noteId, Long userId) {
        Note note = getOwnNote(noteId, userId);   // 确认是自己的，才能删

        // 解析中删除会留下「抽取完成后写回一个已删除笔记的 Document」的脏数据，先挡住。
        // 仍带 5 分钟新鲜度判断：卡死的 parsing 不能永久阻止删除。
        if ("parsing".equals(note.getStatus()) && note.getUpdatedAt() != null
                && note.getUpdatedAt().isAfter(LocalDateTime.now().minusMinutes(5))) {
            throw new BusinessException(409, "笔记正在解析中，等解析结束后再删除");
        }

        neo4jGraphService.deleteNoteGraph(noteId, userId);   // 先清图谱（Document+CONTAINS+孤儿实体）
        noteMapper.deleteById(noteId);
        chunkIndex.invalidate(userId);   // 向量索引里也留着这篇笔记的片段，一起作废
        log.info("笔记删除成功（含图谱级联清理）, id={}", noteId);
    }

    // ==================== 列表（分页） ====================

    /**
     * 单页最多返回多少条。
     *
     * <p>分页的意义是让调用方一批批取，而不是一次把库搬空；
     * 这个上限是接口契约的一部分，必须由服务端守住 ——
     * 只靠前端传 10 不算约束，`size=100000` 一样能拉全库。
     */
    private static final int MAX_PAGE_SIZE = 100;

    /** 没传或传了非法 size 时的默认页大小（与前端默认一致） */
    private static final int DEFAULT_PAGE_SIZE = 10;

    @Override
    public List<NoteVO> listByUser(Long userId, int page, int size) {
        // 夹取而不是报错：分页参数越界是调用方的疏忽，不值得让整个列表失败，
        // 但如果静默忽略上限，就退化成"没有上限"，所以这里必须真的改小。
        int safePage = Math.max(page, 1);
        int safeSize = size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);

        IPage<Note> notePage = new Page<>(safePage, safeSize);
        LambdaQueryWrapper<Note> wrapper = new LambdaQueryWrapper<Note>()
                .eq(Note::getUserId, userId)
                .orderByDesc(Note::getUpdatedAt);

        IPage<Note> result = noteMapper.selectPage(notePage, wrapper);
        return result.getRecords().stream().map(NoteVO::from).toList();
    }

    // ==================== 详情 ====================

    @Override
    public NoteVO getById(Long noteId, Long userId) {
        Note note = getOwnNote(noteId, userId);
        return NoteVO.from(note);
    }

    @Override
    public boolean exists(Long noteId, Long userId) {
        if (noteId == null || userId == null) {
            return false;
        }
        // selectCount 会自动带上 deleted = 0（@TableLogic），这里再按 userId 收窄，避免越权计数
        Long count = noteMapper.selectCount(new LambdaQueryWrapper<Note>()
                .eq(Note::getId, noteId)
                .eq(Note::getUserId, userId));
        return count != null && count > 0;
    }

    // ==================== 搜索 ====================

    @Override
    public List<NoteVO> search(String keyword, Long userId) {
        LambdaQueryWrapper<Note> wrapper = new LambdaQueryWrapper<Note>()
                .eq(Note::getUserId, userId)
                .like(Note::getTitle, keyword)     // 按标题模糊匹配
                .orderByDesc(Note::getUpdatedAt);

        return noteMapper.selectList(wrapper).stream().map(NoteVO::from).toList();
    }

    // ==================== 私有方法：校验笔记归属 ====================

    /**
     * 查出一条笔记，并校验它是否属于当前用户。
     * 不属于 → 抛 403 异常。
     * 所有增删改查都先调这个方法。
     */
    private Note getOwnNote(Long noteId, Long userId) {
        Note note = noteMapper.selectById(noteId);
        if (note == null) {
            throw new BusinessException(404, "笔记不存在");
        }
        if (!note.getUserId().equals(userId)) {
            throw new BusinessException(403, "无权操作此笔记");
        }
        return note;
    }

    // ==================== 标记已解析 ====================

    @Override
    @Transactional
    public void markParsed(Long noteId, Long userId) {
        Note note = getOwnNote(noteId, userId);   // 复用权限校验
        note.setStatus("parsed");
        noteMapper.updateById(note);
        // 上一次的失败原因要清掉，否则会看到「已解析 · 上次失败」这种自相矛盾的状态
        noteMapper.clearParseError(noteId);
        // 只有 parsed 的笔记进向量索引，所以解析完成是「该重建」的信号
        chunkIndex.rebuildAsync(userId);
        log.info("笔记状态更新为已解析, id={}", noteId);
    }

    // ==================== 解析中状态 ====================

    @Override
    public boolean tryMarkParsing(Long noteId, Long userId) {
        getOwnNote(noteId, userId);   // 不存在 404 / 不是自己的 403
        boolean claimed = noteMapper.claimParsing(noteId, userId) > 0;
        if (claimed) {
            log.info("笔记开始解析, id={}", noteId);
        } else {
            log.warn("笔记正在解析中，拒绝重复触发, id={}", noteId);
        }
        return claimed;
    }

    @Override
    public void markParseFailed(Long noteId, Long userId, String error) {
        String reason = error == null ? null : error.length() > 300 ? error.substring(0, 300) : error;
        if (noteMapper.releaseParsing(noteId, reason) > 0) {
            log.warn("解析失败，笔记状态回退为未解析, id={}, 原因={}", noteId, reason);
        }
    }

    // ==================== 解析队列的启动恢复 ====================

    @Override
    @Transactional
    public int resetStaleParsing() {
        int rows = noteMapper.resetAllParsing();
        if (rows > 0) {
            log.info("启动恢复：{} 篇卡在「解析中」的笔记已放回未解析", rows);
        }
        return rows;
    }

    @Override
    public List<NoteBrief> listRecentDrafts() {
        return noteMapper.selectRecentDrafts().stream()
                .map(n -> new NoteBrief(n.getId(), n.getUserId()))
                .toList();
    }
}