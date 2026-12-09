package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.dto.UpdateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.NoteImportService;
import com.pkq.knowledgegraph.service.NoteService;
import com.pkq.knowledgegraph.service.Neo4jGraphService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/notes")
@RequiredArgsConstructor
public class NoteController {

    private final NoteService noteService;
    private final NoteImportService noteImportService;
    private final Neo4jGraphService neo4jGraphService;

    // ==================== 创建 ====================

    @PostMapping
    public Result<NoteVO> create(@Valid @RequestBody CreateNoteRequest request) {
        Long userId = getCurrentUserId();
        NoteVO vo = noteService.create(request, userId);
        return Result.ok(vo);
    }

    // ==================== 文件导入 ====================

    /**
     * 上传 .md / .txt 导入为笔记（只建笔记，解析由前端再调 POST /api/notes/{id}/parse）。
     *
     * 只收单文件：多文件由前端逐个调用，一篇失败不影响其它篇，
     * 也不用在这里处理「部分成功」的响应结构。
     */
    @PostMapping("/import")
    public Result<NoteVO> importFile(@RequestParam("file") MultipartFile file) {
        Long userId = getCurrentUserId();
        return Result.ok(noteImportService.importFile(file, userId));
    }

    // ==================== 更新 ====================

    @PutMapping("/{id}")
    public Result<NoteVO> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateNoteRequest request) {
        Long userId = getCurrentUserId();
        NoteVO vo = noteService.update(id, request, userId);
        return Result.ok(vo);
    }

    // ==================== 删除 ====================

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        Long userId = getCurrentUserId();
        noteService.delete(id, userId);
        return Result.ok();
    }

    // ==================== 列表 ====================

    @GetMapping
    public Result<List<NoteVO>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        Long userId = getCurrentUserId();
        List<NoteVO> list = noteService.listByUser(userId, page, size);
        return Result.ok(list);
    }

    // ==================== 详情 ====================

    @GetMapping("/{id}")
    public Result<NoteVO> detail(@PathVariable Long id) {
        Long userId = getCurrentUserId();
        NoteVO vo = noteService.getById(id, userId);
        return Result.ok(vo);
    }

    // ==================== 单篇笔记的图谱 ====================

    /**
     * 这篇笔记在图谱里贡献的那一块：它抽出的实体 + 这些实体的一跳外连邻居。
     * 阅读页用它把「这篇笔记 → 图里的位置」接上。
     */
    @GetMapping("/{id}/graph")
    public Result<com.pkq.knowledgegraph.model.vo.GraphVO> graph(@PathVariable Long id) {
        Long userId = getCurrentUserId();
        return Result.ok(neo4jGraphService.getNoteGraph(id, userId));
    }

    // ==================== 搜索 ====================

    @GetMapping("/search")
    public Result<List<NoteVO>> search(@RequestParam String keyword) {
        Long userId = getCurrentUserId();
        List<NoteVO> list = noteService.search(keyword, userId);
        return Result.ok(list);
    }

    // ==================== 从安全上下文拿当前用户 ID ====================

    /**
     * JwtAuthenticationFilter 已经把 UserPrincipal 放进了 SecurityContextHolder。
     * 这里直接取出来，拿到 userId。
     * 全程不查数据库。
     */
    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}