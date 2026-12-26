package com.worktrace.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 登录演示用户，对应表 sys_user。
 * createTime → create_time 由 MyBatis-Plus 驼峰转下划线自动映射。
 */
@Data
@TableName("sys_user")
public class SysUser {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String username;

    /** 库中为 BCrypt 哈希（演示数据可为明文），永不写入日志/响应 */
    private String password;

    private String nickname;

    /** 账号状态：1=正常 0=禁用（15_sys_user_status.sql 迁移新增） */
    private Integer status;

    /** 最近登录时间 */
    private LocalDateTime lastLogin;

    private LocalDateTime createTime;
}
