package com.pkq.knowledgegraph.model.vo;

import com.pkq.knowledgegraph.model.entity.User;
import lombok.Data;

import java.time.LocalDateTime;

/** 个人资料返回体。刻意不含 password 字段，也不含 deleted */
@Data
public class UserVO {

    private Long id;
    private String username;
    private String email;
    private String avatarUrl;

    /** 注册时间，个人页用来显示「加入时间」 */
    private LocalDateTime createdAt;

    public static UserVO of(User user) {
        UserVO vo = new UserVO();
        vo.setId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setEmail(user.getEmail());
        vo.setAvatarUrl(user.getAvatarUrl());
        vo.setCreatedAt(user.getCreatedAt());
        return vo;
    }
}
