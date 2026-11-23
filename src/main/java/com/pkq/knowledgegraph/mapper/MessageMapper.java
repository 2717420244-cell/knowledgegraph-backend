package com.pkq.knowledgegraph.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pkq.knowledgegraph.model.entity.Message;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface MessageMapper extends BaseMapper<Message> {

    /**
     * 一次查出多个会话的消息数。
     *
     * <p>会话列表如果对每个会话各查一次 count，50 个会话就是 50 次往返；
     * 这里用 group by 聚合，列表接口只多一次查询。
     */
    @Select("""
            <script>
            SELECT conversation_id AS conversationId, COUNT(*) AS cnt
            FROM message
            WHERE user_id = #{userId}
              AND conversation_id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY conversation_id
            </script>
            """)
    List<Map<String, Object>> countByConversations(@Param("userId") Long userId,
                                                   @Param("ids") List<Long> ids);
}
