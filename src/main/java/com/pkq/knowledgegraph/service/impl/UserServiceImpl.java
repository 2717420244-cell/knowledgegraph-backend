package com.pkq.knowledgegraph.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.UserMapper;
import com.pkq.knowledgegraph.model.dto.LoginRequest;
import com.pkq.knowledgegraph.model.dto.LoginResponse;
import com.pkq.knowledgegraph.model.dto.RegisterRequest;
import com.pkq.knowledgegraph.model.entity.User;
import com.pkq.knowledgegraph.security.JwtTokenProvider;
import com.pkq.knowledgegraph.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;

    // ==================== 注册 ====================

    @Override
    @Transactional    // 数据库事务：要么全成功，要么全失败
    public void register(RegisterRequest request) {

        // 1. 检查用户名是否已存在
        Long count = userMapper.selectCount(
                new LambdaQueryWrapper<User>()
                        .eq(User::getUsername, request.getUsername()));
        if (count > 0) {
            throw new BusinessException(400, "用户名已存在");
        }

        // 2. BCrypt 加密密码
        User user = new User();
        user.setUsername(request.getUsername());
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setEmail(request.getEmail());

        // 3. 写入数据库
        userMapper.insert(user);
        log.info("用户注册成功: {}", user.getUsername());
    }

    // ==================== 登录 ====================

    @Override
    public LoginResponse login(LoginRequest request) {

        // 1. 查用户
        User user = userMapper.selectOne(
                new LambdaQueryWrapper<User>()
                        .eq(User::getUsername, request.getUsername()));

        // 2. 用户不存在
        if (user == null) {
            throw new BadCredentialsException("用户名或密码错误");
        }

        // 3. 密码不对
        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw new BadCredentialsException("用户名或密码错误");
        }

        // 4. 都正确，生成 JWT Token
        String token = jwtTokenProvider.generateToken(user.getId(),
                user.getUsername());
        log.info("用户登录成功: {}", user.getUsername());

        return LoginResponse.of(
                token,
                jwtTokenProvider.getExpiration(),
                user.getUsername());
    }
}