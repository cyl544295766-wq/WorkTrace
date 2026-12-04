package com.worktrace.task.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 更新任务请求（PUT /api/tasks）。
 * <b>部分更新</b>：字段为 null 则不修改（MyBatis-Plus 按 NOT_NULL 策略生成 SET）——
 * 「未提交」与「清空」由此区分：想把列写成 NULL 必须走 {@code clearFields} 显式声明。
 * id 必填；归属校验（id + user_id）在 Service 完成。
 */
public record TaskUpdateReq(
        @NotNull(message = "id 不能为空")
        Long id,

        String title,

        String content,

        @Min(value = 0, message = "状态取值 0-3")
        @Max(value = 3, message = "状态取值 0-3")
        Integer status,

        /** 进度 0-100（叶子任务手动维护；空=不修改/默认 0） */
        @Min(value = 0, message = "进度取值 0-100")
        @Max(value = 100, message = "进度取值 0-100")
        Integer progress,

        @Min(value = 1, message = "优先级取值 1-3")
        @Max(value = 3, message = "优先级取值 1-3")
        Integer priority,

        LocalDate planDate,

        BigDecimal actualHours,

        /** 业务分类（空=不修改；层级 parentId 创建后不可变，需换父请删除重建） */
        @Size(max = 32, message = "分类最长 32 字")
        String category,

        /** 重点标记 1=重点 0=普通（空=不修改） */
        @Min(value = 0, message = "重点标记取值 0-1")
        @Max(value = 1, message = "重点标记取值 0-1")
        Integer isKey,

        /**
         * 任务范围 COMPANY/PERSONAL（空=不修改，普通更新必须保留原范围）。
         * 传入与原值不同的范围会被 400 拒绝——范围变更只能走整棵子树迁移接口，
         * 防止单节点改范围把个人任务改回公司任务或造成父子范围不一致。
         */
        @Pattern(regexp = "COMPANY|PERSONAL", message = "任务范围须为 COMPANY 或 PERSONAL")
        String taskScope,

        /**
         * 明确清空的字段列表（空/null=不执行任何清空）。
         *
         * <p>与「字段未提交」的区别：未提交（null）= 保留原值；列入本列表 = 把该列写成 NULL。
         * 白名单：planDate（计划日期）、actualHours（实际工时）；白名单外的字段名 400 拒绝，
         * 不静默忽略。同一字段既给了非空值又要求清空 → 400（语义冲突）。
         */
        List<String> clearFields
) {
}
