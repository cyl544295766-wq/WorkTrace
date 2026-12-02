package com.worktrace.task.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.worktrace.task.entity.BizTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * biz_task 表 CRUD。
 * {@code @Mapper} 由 MyBatis-Plus 的 AutoConfiguredMapperScannerRegistrar 自动扫描注册（无需 @MapperScan）。
 * 实体无 deleted 字段 → 删除为物理 DELETE（不受全局 logic-delete 影响）。
 */
@Mapper
public interface BizTaskMapper extends BaseMapper<BizTask> {

    /**
     * 会话级：把当前连接的 InnoDB 行锁等待上限设为 seconds 秒。
     *
     * <p>必须在事务内调用（走事务绑定的那条连接）；MySQL 默认 50s 会让并发冲突时的请求
     * 挂死前端，压到 {@link com.worktrace.task.service.TaskTreeLocks#LOCK_WAIT_SECONDS} 秒后
     * 超时会以 1205 报错，由 TaskTreeLocks.guard 翻译成 429 明确提示。
     * 连接池复用连接会保留该值，5s 对无锁等待的正常请求无影响。
     *
     * @return 语句影响行数（SET 固定返回 0，仅占位；MyBatis 不允许 void 的 @Update）
     */
    @Update("SET SESSION innodb_lock_wait_timeout = #{seconds}")
    int setLockWaitTimeout(@Param("seconds") int seconds);
}
