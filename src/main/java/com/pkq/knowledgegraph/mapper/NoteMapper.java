package com.pkq.knowledgegraph.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pkq.knowledgegraph.model.entity.Note;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

@Mapper
public interface NoteMapper extends BaseMapper<Note> {

    /**
     * 抢占「解析中」状态：只有当前不是 parsing（或上一次 parsing 已超时）才能抢到。
     *
     * 用一条带条件的 UPDATE 做并发控制，而不是「先查状态、再改状态」——
     * 后者两个并发请求会同时通过检查，等于没防重复解析。
     *
     * 5 分钟阈值是给进程崩溃兜底的：卡在 parsing 的笔记过了这个时间能重新解析，
     * 否则一次断电就留下一篇永远解析不了的笔记。
     */
    @Update("UPDATE note SET status = 'parsing', updated_at = NOW() "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted = 0 "
            + "AND (status <> 'parsing' OR updated_at < DATE_SUB(NOW(), INTERVAL 5 MINUTE))")
    int claimParsing(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 解析失败/异常时把状态放回 draft。
     * 条件里带 status = 'parsing'，避免把已经 parsed 的笔记打回未解析。
     */
    @Update("UPDATE note SET status = 'draft' WHERE id = #{id} AND status = 'parsing'")
    int releaseParsing(@Param("id") Long id);

    /**
     * 只取正文（复习出题的「出处核验」用）。
     *
     * <p>只 select id 与 content：48 篇笔记的正文一次读回来是几十 KB，
     * 但把 title 等列也带上没有意义——核验只看正文里有没有那两个概念名。
     */
    @Select("<script>"
            + "SELECT id, content FROM note WHERE user_id = #{userId} AND deleted = 0 "
            + "AND id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + "</script>")
    List<Note> selectContents(@Param("userId") Long userId, @Param("ids") Collection<Long> ids);

    /**
     * 启动恢复：把卡在 parsing 的笔记全部放回 draft。
     *
     * <p>队列是内存实现，进程一崩，「解析中」这个状态就再没人推进了。
     * 启动时统一重置，这些笔记随后会被 {@link #selectRecentDrafts()} 重新挑出来入队。
     * 只重置解析中、不动 parsed —— 已解析的笔记不该因为重启变成待解析。
     */
    @Update("UPDATE note SET status = 'draft' WHERE status = 'parsing' AND deleted = 0")
    int resetAllParsing();

    /**
     * 启动恢复：最近 2 小时写入过、有正文、还没解析的笔记。
     *
     * <p>只取最近 2 小时是为了给恢复范围划一条界线：演示库里躺着几天前的草稿
     * （用户写完没想解析），重启后一起送进队列等于替他花钱调模型。
     */
    @Select("SELECT id, user_id FROM note WHERE deleted = 0 AND status = 'draft' "
            + "AND CHAR_LENGTH(IFNULL(content, '')) > 0 "
            + "AND updated_at > DATE_SUB(NOW(), INTERVAL 2 HOUR)")
    List<Note> selectRecentDrafts();
}
