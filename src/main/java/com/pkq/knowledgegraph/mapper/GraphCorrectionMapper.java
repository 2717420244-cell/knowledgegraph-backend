package com.pkq.knowledgegraph.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pkq.knowledgegraph.model.entity.GraphCorrection;
import org.apache.ibatis.annotations.Mapper;

/**
 * 纠错登记。只有两种访问：按 userId 插入一条、按 userId 全量读出，
 * BaseMapper 足够，不需要自定义 SQL。
 */
@Mapper
public interface GraphCorrectionMapper extends BaseMapper<GraphCorrection> {
}
