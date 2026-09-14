package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.CreateNoteRequest;
import com.pkq.knowledgegraph.model.dto.UpdateNoteRequest;
import com.pkq.knowledgegraph.model.vo.NoteVO;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.NoteService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/notes")
@RequiredArgsConstructor
public class NoteController {

    private final NoteService noteService;

    // ==================== 创建 ====================

    @PostMapping
    public Result<NoteVO> create(@Valid @RequestBody CreateNoteRequest request) {
        Long userId = getCurrentUserId();
        NoteVO vo = noteService.create(request, userId);
        return Result.ok(vo);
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