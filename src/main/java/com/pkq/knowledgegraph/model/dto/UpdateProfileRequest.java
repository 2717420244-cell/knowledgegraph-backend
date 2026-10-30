package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 修改个人资料：只允许改邮箱与头像地址，用户名不可改（它是登录标识） */
@Data
public class UpdateProfileRequest {

    @Email(message = "邮箱格式不正确")
    @Size(max = 128, message = "邮箱最长 128 个字符")
    private String email;

    @Size(max = 512, message = "头像地址最长 512 个字符")
    private String avatarUrl;
}
