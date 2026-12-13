package com.worktrace.task.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.worktrace.task.entity.BizTaskLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/** 任务跟进记录表访问 */
@Mapper
public interface BizTaskLogMapper extends BaseMapper<BizTaskLog> {

    /**
     * A6：按任务分批取「每个任务最近 perTask 条**有效**跟进」（窗口函数按任务分组截断）。
     *
     * <p>与旧的「单查询 LIMIT 200」相比：单个高产任务不能再挤占其他任务的跟进
     * （公平性），行数上界 = 任务数 × perTask（有界）；user_id + 范围子查询 + 日期
     * 三重隔离保留；ORDER BY 带 id 决序，同时间戳顺序顺序稳定（调用方再做全局排序）。
     *
     * <p><b>空白过滤必须发生在 ROW_NUMBER 排名之前</b>（A6r3）：否则窗口先按时间取
     * 最近 3 条、Java 再剔除空白，较早的有效跟进会被纯空白记录挤掉。SQL 用
     * {@code REGEXP '[^[:space:]]'}（ICU White_Space：空格/制表/换行/回车/NBSP/全角空格等）
     * 判定「含至少一个可见字符」——与 Java 层 {@code hasVisibleContent} 口径对齐；
     * NULL/空串天然不匹配。正则仅作用于已按 user + 日期 + 任务ID 约束的候选行
     * （索引路径不变），不引入全表扫描；不放大 perTask LIMIT。过滤后仍按
     * create_time DESC, id DESC 取每任务最近的有效记录。
     */
    @Select("""
            <script>
            SELECT id, task_id, user_id, log_type, content, create_time FROM (
              SELECT id, task_id, user_id, log_type, content, create_time,
                     ROW_NUMBER() OVER (PARTITION BY task_id ORDER BY create_time DESC, id DESC) AS rn
              FROM biz_task_log
              WHERE user_id = #{userId}
                AND create_time &gt;= #{from} AND create_time &lt; #{to}
                AND content IS NOT NULL
                AND content REGEXP '[^[:space:]]'
                AND task_id IN (SELECT id FROM biz_task WHERE user_id = #{userId} AND task_scope = #{scope})
                AND task_id IN
                <foreach collection="taskIds" item="tid" open="(" separator="," close=")">#{tid}</foreach>
            ) ranked WHERE ranked.rn &lt;= #{perTask}
            </script>
            """)
    List<BizTaskLog> selectLatestPerTask(@Param("userId") Long userId, @Param("scope") String scope,
                                          @Param("from") LocalDateTime from, @Param("to") LocalDateTime to,
                                          @Param("taskIds") List<Long> taskIds, @Param("perTask") int perTask);
}
