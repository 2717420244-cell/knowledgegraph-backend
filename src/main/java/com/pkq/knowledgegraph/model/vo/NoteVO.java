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