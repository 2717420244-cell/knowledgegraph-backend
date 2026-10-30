package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ChangePasswordRequest;
import com.pkq.knowledgegraph.model.dto.UpdateProfileRequest;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.model.vo.UserVO;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

/**
 * 个人中心接口。
 *
 * 单独放在 /api/user 而不是塞进 /api/auth：后者在 SecurityConfig 里是白名单，
 * 个人资料相关接口必须登录才能调，放进去会变成匿名可访问。
 */
@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;

    /** GET /api/user/me */
    @GetMapping("/me")
    public Result<UserVO> me() {
        return Result.ok(userService.me(getCurrentUserId()));
    }

    /** PUT /api/user/profile  Body: {"email": "...", "avatarUrl": "..."} */
    @PutMapping("/profile")
    public Result<UserVO> updateProfile(@Valid @RequestBody UpdateProfileRequest request) {
        return Result.ok(userService.updateProfile(getCurrentUserId(), request));
    }

    /** PUT /api/user/password  Body: {"oldPassword": "...", "newPassword": "..."} */
    @PutMapping("/password")
    public Result<Void> changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        userService.changePassword(getCurrentUserId(), request);
        return Result.ok();
    }

    /** DELETE /api/user/me  注销账号（逻辑删除，当前 Token 下一次请求即失效） */
    @DeleteMapping("/me")
    public Result<Void> deactivate() {
        userService.deactivate(getCurrentUserId());
        return Result.ok();
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
