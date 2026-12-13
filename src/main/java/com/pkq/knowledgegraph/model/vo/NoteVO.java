package com.pkq.knowledgegraph.model.vo;

import com.pkq.knowledgegraph.model.entity.Note;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class NoteVO {

    private Long id;
    private String title;
    private String content;
    private String fileType;
    private String status;
    private String sourceUrl;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /**
     * 是否在解析队列里排队（不入库，只在列表接口里按内存队列回填）。
     *
     * <p>状态只有 draft / parsing / parsed 三个，用户分不清「等着解析」和「压根没打算解析」。
     * 这个字段让列表能显示「排队中」，队列清空后自然变回 false。
     */
    private Boolean queued;

    /**
     * Entity → VO。把 Note 转成前端需要的格式。
     * 隐藏了 userId 和 deleted——这两个字段不应该暴露给前端。
     */
    public static NoteVO from(Note note) {
        NoteVO vo = new NoteVO();
        vo.setId(note.getId());
        vo.setTitle(note.getTitle());
        vo.setContent(note.getContent());
        vo.setFileType(note.getFileType());
        vo.setStatus(note.getStatus());
        vo.setSourceUrl(note.getSourceUrl());
        vo.setCreatedAt(note.getCreatedAt());
        vo.setUpdatedAt(note.getUpdatedAt());
        return vo;
    }
}