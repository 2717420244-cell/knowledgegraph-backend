package com.pkq.knowledgegraph.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pkq.knowledgegraph.exception.BusinessException;
import com.pkq.knowledgegraph.mapper.UserMapper;
import com.pkq.knowledgegraph.model.dto.ChangePasswordRequest;
import com.pkq.knowledgegraph.model.dto.LoginRequest;
import com.pkq.knowledgegraph.model.dto.LoginResponse;
import com.pkq.knowledgegraph.model.dto.RegisterRequest;
import com.pkq.knowledgegraph.model.dto.UpdateProfileRequest;
import com.pkq.knowledgegraph.model.entity.User;
import com.pkq.knowledgegraph.model.vo.UserVO;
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

    // ==================== 个人资料 ====================

    @Override
    public UserVO me(Long userId) {
        return UserVO.of(requireUser(userId));
    }

    @Override
    @Transactional
    public UserVO updateProfile(Long userId, UpdateProfileRequest request) {
        User user = requireUser(userId);

        // 邮箱允许清空（传空串等价于不填），但填了就必须是合法地址
        String email = request.getEmail() == null ? null : request.getEmail().trim();
        user.setEmail(email == null || email.isEmpty() ? null : email);
        user.setAvatarUrl(request.getAvatarUrl());

        userMapper.updateById(user);
        log.info("用户 {} 更新了个人资料", user.getUsername());
        return UserVO.of(user);
    }

    @Override
    @Transactional
    public void changePassword(Long userId, ChangePasswordRequest request) {
        User user = requireUser(userId);

        // 必须验旧密码：否则 Token 一旦泄漏，攻击者可直接改密码锁死账号
        if (!passwordEncoder.matches(request.getOldPassword(), user.getPassword())) {
            throw new BusinessException(400, "原密码不正确");
        }
        if (passwordEncoder.matches(request.getNewPassword(), user.getPassword())) {
            throw new BusinessException(400, "新密码不能与原密码相同");
        }

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userMapper.updateById(user);
        log.info("用户 {} 修改了密码", user.getUsername());
    }

    /**
     * 注销账号：逻辑删除（MyBatis-Plus @TableLogic 会把 deleted 置 1）。
     *
     * 为什么不物理删除：笔记、图谱、问答历史都带 user_id，物理删用户会留下无主数据；
     * 保留数据也方便误点后人工恢复。
     * Token 不需要手动吊销 —— JwtAuthenticationFilter 每次请求都会按用户名查库，
     * 用户查不到就按未认证处理，下一请求即失效。
     */
    @Override
    @Transactional
    public void deactivate(Long userId) {
        User user = requireUser(userId);
        userMapper.deleteById(user.getId());
        log.info("用户 {} 注销账号", user.getUsername());
    }

    /** 取当前用户；查不到说明账号已被注销 */
    private User requireUser(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(401, "账号不存在或已注销，请重新登录");
        }
        return user;
    }
}