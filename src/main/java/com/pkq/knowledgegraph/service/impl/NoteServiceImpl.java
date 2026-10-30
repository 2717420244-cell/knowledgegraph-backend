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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class NoteServiceImpl implements NoteService {

    private final NoteMapper noteMapper;
    private final Neo4jGraphService neo4jGraphService;

    // ==================== 创建 ====================

    @Override
    @Transactional
    public NoteVO create(CreateNoteRequest request, Long userId) {
        Note note = new Note();
        note.setUserId(userId);
        note.setTitle(request.getTitle());
        note.setContent(request.getContent());
        note.setSourceUrl(request.getSourceUrl());
        note.setFileType("markdown");
        note.setStatus("draft");

        noteMapper.insert(note);
        log.info("笔记创建成功, id={}, userId={}", note.getId(), userId);
        return NoteVO.from(note);
    }

    // ==================== 更新 ====================

    @Override
    @Transactional
    public NoteVO update(Long noteId, UpdateNoteRequest request, Long userId) {
        Note note = getOwnNote(noteId, userId);   // 先确认是自己的笔记

        if (request.getTitle() != null) {
            note.setTitle(request.getTitle());
        }
        if (request.getContent() != null) {
            note.setContent(request.getContent());
        }

        noteMapper.updateById(note);
        log.info("笔记更新成功, id={}", noteId);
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
        log.info("笔记删除成功（含图谱级联清理）, id={}", noteId);
    }

    // ==================== 列表（分页） ====================

    @Override
    public List<NoteVO> listByUser(Long userId, int page, int size) {
        IPage<Note> notePage = new Page<>(page, size);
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
    public void markParseFailed(Long noteId, Long userId) {
        if (noteMapper.releaseParsing(noteId) > 0) {
            log.warn("解析失败，笔记状态回退为未解析, id={}", noteId);
        }
    }
}