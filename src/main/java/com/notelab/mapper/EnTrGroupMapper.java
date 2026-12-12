package com.notelab.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.notelab.model.entity.EnTrGroup;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

/** en_tr_groups 表 Mapper（每日英语翻译练习 · 句子组）。 */
public interface EnTrGroupMapper extends BaseMapper<EnTrGroup> {

    /** 组列表 + 句子数（子查询统计，避免额外一次全表扫描） */
    @Select("""
            SELECT g.id, g.title, g.status, g.activated_date, g.source, g.scenario, g.note,
                   g.created_by, g.created_at, g.updated_at,
                   (SELECT COUNT(*) FROM en_tr_sentences s WHERE s.group_id = g.id) AS sentence_count
            FROM en_tr_groups g
            ORDER BY g.id DESC""")
    List<Map<String, Object>> selectGroupsWithCount();

    @Select("""
            SELECT g.id, g.title, g.scenario, COUNT(s.id) AS sentence_count,
                   SUM(CASE WHEN EXISTS (
                       SELECT 1 FROM en_tr_submissions a
                       WHERE a.c_user_id = #{userId} AND a.sentence_id = s.id
                   ) THEN 1 ELSE 0 END) AS practiced_count
            FROM en_tr_groups g
            JOIN en_tr_sentences s ON s.group_id = g.id
            WHERE g.status = 'used'
            GROUP BY g.id, g.title, g.scenario
            ORDER BY g.id""")
    List<Map<String, Object>> selectPublishedChapters(@Param("userId") long userId);

    @Update("""
            UPDATE en_tr_groups g
            SET g.activated_date = CASE WHEN g.status = 'used'
                THEN COALESCE(g.activated_date, CURRENT_DATE) ELSE CURRENT_DATE END, g.status = 'used'
            WHERE g.id = #{id}
              AND EXISTS (SELECT 1 FROM en_tr_sentences s WHERE s.group_id = g.id)""")
    int publishChapter(@Param("id") long id);
}
