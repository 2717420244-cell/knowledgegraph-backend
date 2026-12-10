package com.pkq.knowledgegraph.controller;

import com.pkq.knowledgegraph.model.dto.ReviewAnswerRequest;
import com.pkq.knowledgegraph.model.vo.Result;
import com.pkq.knowledgegraph.model.vo.ReviewAnswerVO;
import com.pkq.knowledgegraph.model.vo.ReviewMasteryVO;
import com.pkq.knowledgegraph.model.vo.ReviewPlanVO;
import com.pkq.knowledgegraph.model.vo.ReviewSessionVO;
import com.pkq.knowledgegraph.security.UserPrincipal;
import com.pkq.knowledgegraph.service.ReviewService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 复习（掌握度测量）：出题、判分、掌握度地图。
 *
 * <p>题目不带答案、判分不调模型——这是这套功能能被当作「证据」的前提。
 */
@RestController
@RequestMapping("/api/review")
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewService reviewService;

    /**
     * 出一轮题（默认 20 道）。返回里不含答案。
     *
     * <p>带 {@code focus} 时优先只考这个概念的可用关系；聚焦不足会放宽范围，
     * 返回的 {@code focusFallback} 与 {@code hint} 会说明。
     *
     * <p>带 {@code target} 时按图谱的「前置优先」顺序出题（{@link com.pkq.knowledgegraph.service.ReviewOrderService}）：
     * 目标概念排最后，越远的前置越靠前。
     * GET /api/review/session?size=10&target=真核细胞
     */
    @GetMapping("/session")
    public Result<ReviewSessionVO> session(@RequestParam(defaultValue = "20") int size,
                                           @RequestParam(required = false) String focus,
                                           @RequestParam(required = false) String target,
                                           @RequestParam(required = false) String concept) {
        return Result.ok(reviewService.session(getCurrentUserId(), size, focus, target, concept));
    }

    /**
     * 复习计划：测过什么、还差什么、下一步练哪个（建议句由规则生成，不调模型）。
     * GET /api/review/plan
     */
    @GetMapping("/plan")
    public Result<ReviewPlanVO> plan() {
        return Result.ok(reviewService.plan(getCurrentUserId()));
    }

    /**
     * 提交一道题的答案，返回对错、正确答案、解释与出处笔记。
     * POST /api/review/answer
     */
    @PostMapping("/answer")
    public Result<ReviewAnswerVO> answer(@Valid @RequestBody ReviewAnswerRequest request) {
        return Result.ok(reviewService.answer(getCurrentUserId(), request));
    }

    /**
     * 掌握度地图：薄弱 / 待巩固 / 掌握 / 待测的分布。
     * GET /api/review/mastery
     */
    @GetMapping("/mastery")
    public Result<ReviewMasteryVO> mastery() {
        return Result.ok(reviewService.mastery(getCurrentUserId()));
    }

    private Long getCurrentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal principal = (UserPrincipal) auth.getPrincipal();
        return principal.getUserId();
    }
}
