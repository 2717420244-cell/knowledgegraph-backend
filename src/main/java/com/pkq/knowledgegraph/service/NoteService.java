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
}