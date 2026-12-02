package com.worktrace.task.service;

import com.worktrace.common.exception.BizException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TaskTreeLocks#guard} 的锁冲突翻译单元测试（无数据库、不依赖容器）。
 *
 * <p>约束：1205 等待超时 / 1213 死锁（以及 Spring 翻译出的锁类异常）→ 明确 429；
 * 非锁冲突的数据异常必须原样抛出、不得一律包装成 429；业务异常直接透传。
 */
class TaskTreeLocksGuardTest {

    private static SQLException sql(int vendorCode) {
        return new SQLException("mock sql error", "HY000", vendorCode);
    }

    @Test
    void mapsLockWaitTimeoutToConflict429() {
        BizException e = assertThrows(BizException.class, () ->
                TaskTreeLocks.guard(() -> {
                    throw new CannotAcquireLockException("lock wait timeout exceeded", sql(1205));
                }));
        assertEquals(429, e.getCode());
        assertTrue(e.getMessage().contains("稍后重试"), e.getMessage());
    }

    @Test
    void mapsDeadlockToConflict429() {
        BizException e = assertThrows(BizException.class, () ->
                TaskTreeLocks.guard(() -> {
                    throw new DeadlockLoserDataAccessException("deadlock found", sql(1213));
                }));
        assertEquals(429, e.getCode());
        assertTrue(e.getMessage().contains("稍后重试"), e.getMessage());
    }

    @Test
    void mapsLockClassNamesWithoutSqlCause() {
        // Spring 翻译后可能不再携带 SQLException：按异常类名兜底识别
        BizException e = assertThrows(BizException.class, () ->
                TaskTreeLocks.guard(() -> {
                    throw new CannotAcquireLockException("no cause attached");
                }));
        assertEquals(429, e.getCode());
    }

    @Test
    void rethrowsNonLockDataAccessExceptionUnchanged() {
        // 唯一键冲突等非锁冲突：原样抛出，语义不变（会走全局兜底 500，而不是误报 429）
        DataIntegrityViolationException original =
                new DataIntegrityViolationException("duplicate key", sql(1062));
        DataIntegrityViolationException thrown = assertThrows(DataIntegrityViolationException.class, () ->
                TaskTreeLocks.guard(() -> {
                    throw original;
                }));
        assertSame(original, thrown, "非锁冲突异常必须原样抛出，不能包装成 429");
    }

    @Test
    void passesBusinessExceptionThroughUnchanged() {
        // 业务异常（400/404 等）不经翻译：guard 只认 DataAccessException
        BizException original = new BizException(400, "父任务不存在或无权操作");
        BizException thrown = assertThrows(BizException.class, () ->
                TaskTreeLocks.guard(() -> {
                    throw original;
                }));
        assertSame(original, thrown);
        assertEquals(400, thrown.getCode());
    }

    @Test
    void returnsWorkResultOnSuccess() {
        assertEquals(7, (int) TaskTreeLocks.guard(() -> 7));
    }
}
