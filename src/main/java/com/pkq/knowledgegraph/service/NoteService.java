package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.dto.UpdateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;

import java.util.List;

public interface NoteService {

    NoteVO create(CreateNoteRequest request, Long userId);

    NoteVO update(Long noteId, UpdateNoteRequest request, Long userId);

    void delete(Long noteId, Long userId);

    List<NoteVO> listByUser(Long userId, int page, int size);

    NoteVO getById(Long noteId, Long userId);

    List<NoteVO> search(String keyword, Long userId);

    /**
     * 把笔记状态标记为已解析。
     */
    void markParsed(Long noteId, Long userId);

    /**
     * 抢占「解析中」状态（draft → parsing）。
     *
     * @return true 表示抢到了，可以开始解析；false 表示这篇笔记正在被解析
     *         （或上一次解析还没超时），调用方应提示用户稍后再试
     */
    boolean tryMarkParsing(Long noteId, Long userId);

    /**
     * 解析失败时把状态回退为 draft（仅当仍处于 parsing）。
     */
    void markParseFailed(Long noteId, Long userId);
}