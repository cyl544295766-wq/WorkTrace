package com.worktrace.task.dto;

/**
 * 完成/取消完成请求（PUT /api/tasks/{id}/completion）。
 *
 * <p>{@code completed=true} 级联完成整棵子树并向上派生祖先；
 * {@code completed=false} 级联取消整棵子树并向上回退祖先。
 * 状态、进度与完成时间全部由服务端按统一规则计算，客户端不得传入完成时间。
 */
public record TaskCompletionReq(boolean completed) {
}
