package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.dto.UpdateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;

import java.util.List;

public interface NoteService {

    NoteVO create(CreateNoteRequest request, Long userId);

    /**
     * 导入判重：同一用户下正文 MD5 相同的已存在笔记（不含已删除）。
     *
     * <p>返回 VO 而不是实体，是因为调用方（导入接口）要把它原样回给前端：
     * 前端据此显示「已存在，跳过」，而不是再显示一次新建成功。
     *
     * @return 命中的笔记；没有则返回 null
     */
    NoteVO findByContentHash(Long userId, String contentHash);

    NoteVO update(Long noteId, UpdateNoteRequest request, Long userId);

    void delete(Long noteId, Long userId);

    List<NoteVO> listByUser(Long userId, int page, int size);

    NoteVO getById(Long noteId, Long userId);

    /**
     * 笔记是否还存在（未逻辑删除）。
     *
     * <p>给异步解析用：抽取完成到写图之间可能隔着十几秒，这期间笔记可能已被删除。
     * 不能用 {@link #getById} 代替——它在不存在时抛 404，而这里需要的是「安静地问一句」。
     */
    boolean exists(Long noteId, Long userId);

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
     * 解析失败时把状态回退为 draft（仅当仍处于 parsing），并记下失败原因。
     *
     * @param error 失败原因，会写进 note.parse_error 供界面显示；
     *              限流这类「只是排早了」的情况传 null，不污染界面
     */
    void markParseFailed(Long noteId, Long userId, String error);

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