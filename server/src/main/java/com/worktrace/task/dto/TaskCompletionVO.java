package com.worktrace.task.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 完成类操作的确认结果（完成接口 / 级联删除接口共用）：
 * 返回本次操作<b>实际发生变化</b>的任务（目标、受影响后代与祖先），供前端精确同步本地状态，
 * 不再由前端逐条回写父级状态。
 *
 * <p>{@code affectedTasks} 只含真正被更新的行（未变化的任务不出现）；数量过大时可改为
 * 返回影响计数 + 前端受保护回读（当前树规模下直接返回，单操作行数以任务树大小为界）。
 *
 * @param taskId        本次操作的起点任务 id
 * @param completed     完成接口的请求语义（true=完成 / false=取消）；删除接口为 null
 * @param affectedCount 实际变化的任务行数
 * @param affectedTasks 变化明细（id / 最终状态 / 最终进度 / 最终完成时间，finishTime=null 表示已清空）
 */
public record TaskCompletionVO(
        Long taskId,
        Boolean completed,
        int affectedCount,
        List<Affected> affectedTasks) {

    /** 单个受影响任务的确认结果（服务端最终值） */
    public record Affected(Long id, Integer status, Integer progress, LocalDateTime finishTime) {
    }
}
