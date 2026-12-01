package com.pkq.knowledgegraph.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 提交一次复习作答。
 *
 * <p>客户端只发两样东西：这道题的<b>凭据</b>（出题时下发的不透明密文）和自己选的选项。
 * 题目三要素在服务端解密凭据后才能得到，正误也由服务端重新推出——
 * 否则改一个布尔值就能刷出「全部掌握」，掌握度也就没有意义了。
 */
@Data
public class ReviewAnswerRequest {

    /** 出题时下发的题目凭据 */
    @NotBlank(message = "题目凭据不能为空")
    private String token;

    /** 用户选中的选项 key（关系题=关系类型，方向题=F/R，多跳题=概念名） */
    @NotBlank(message = "选项不能为空")
    private String chosen;
}
