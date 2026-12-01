package com.pkq.knowledgegraph.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pkq.knowledgegraph.model.entity.ReviewRecord;
import com.pkq.knowledgegraph.model.vo.ReviewFocusStat;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ReviewRecordMapper extends BaseMapper<ReviewRecord> {

    /**
     * 按概念聚合历史成绩。
     *
     * <p>一次查询拿到「每个概念测了几次、对了几次、最后一次什么时候」，
     * 不在 Java 里把全表捞出来再算——复习记录会随使用线性增长，
     * 聚合必须下推到数据库。
     */
    @Select("SELECT focus AS focus, COUNT(*) AS total, "
            + "COALESCE(SUM(correct), 0) AS right_count, MAX(created_at) AS last_at "
            + "FROM review_record WHERE user_id = #{userId} GROUP BY focus")
    List<ReviewFocusStat> statsByFocus(@Param("userId") Long userId);

    /**
     * 最近 N 天出过的题目指纹。
     *
     * <p>窗口取 3 天而不是永久：短期去重是为了避免「刚考完又考一遍」，
     * 但错题本来就该重考，永久去重会把最该练的题永久排除。
     */
    @Select("SELECT question_key FROM review_record WHERE user_id = #{userId} "
            + "AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)")
    List<String> recentKeys(@Param("userId") Long userId, @Param("days") int days);
}
