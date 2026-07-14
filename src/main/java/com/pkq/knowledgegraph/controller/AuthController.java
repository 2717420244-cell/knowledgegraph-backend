package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.LoginRequest;
import com.pkq.knowledgegraph.model.dto.LoginResponse;
import com.pkq.knowledgegraph.model.dto.RegisterRequest;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;

    @PostMapping("/register")
    public Result<Void> register(@Valid @RequestBody RegisterRequest request) {
        userService.register(request);
        return Result.ok();
    }

    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        LoginResponse response = userService.login(request);
        return Result.ok(response);
    }
}