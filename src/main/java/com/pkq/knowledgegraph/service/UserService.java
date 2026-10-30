package com.pkq.knowledgegraph.service;

import com.pkq.knowledgegraph.model.dto.ChangePasswordRequest;
import com.pkq.knowledgegraph.model.dto.LoginRequest;
import com.pkq.knowledgegraph.model.dto.LoginResponse;
import com.pkq.knowledgegraph.model.dto.RegisterRequest;
import com.pkq.knowledgegraph.model.dto.UpdateProfileRequest;
import com.pkq.knowledgegraph.model.vo.UserVO;

public interface UserService {
    void register(RegisterRequest request);
    LoginResponse login(LoginRequest request);

    /** 个人资料（不含密码） */
    UserVO me(Long userId);

    /** 修改邮箱 / 头像 */
    UserVO updateProfile(Long userId, UpdateProfileRequest request);

    /** 修改密码：先验旧密码 */
    void changePassword(Long userId, ChangePasswordRequest request);

    /** 注销账号：逻辑删除，Token 会在下一次请求时失效 */
    void deactivate(Long userId);
}
