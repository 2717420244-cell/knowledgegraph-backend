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

    /**
     * 启动恢复：把卡在 parsing 的笔记全部放回 draft，返回受影响行数。
     *
     * <p>解析队列是内存实现，进程退出后「解析中」就没人推进了，启动时必须统一重置。
     */
    int resetStaleParsing();

    /**
     * 启动恢复：最近 2 小时写入过、有正文、仍未解析的笔记（只返回 id 与 userId）。
     *
     * <p>供 {@link ParseQueueService} 在启动时重新入队——队列在内存里，重启即丢。
     */
    List<NoteBrief> listRecentDrafts();

    /** 恢复入队只需要这两个字段，不把整篇正文读出来 */
    record NoteBrief(Long id, Long userId) {
    }
}