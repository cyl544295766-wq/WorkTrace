-- 16: 清理无用户索引的历史 Spring Session（P0-01 修复后处理）
-- 背景：修复前 AuthController 使用 "principalName" 属性名，无法被
--       Spring Session 的 PrincipalNameIndexResolver 识别，导致
--       PRINCIPAL_NAME 列未填充（NULL），无法按用户定位会话。
-- 策略：对无法可靠识别归属的历史会话执行安全失效——直接删除。
--       这些会话本来就不能被按用户管理（强制退出无法定位），失效是安全的。
--       已正确索引的会话（PRINCIPAL_NAME 非 NULL）不受影响。
-- 执行方式：root/DBA 手工执行，幂等可重复。

USE work_system;

-- 删除 PRINCIPAL_NAME 为空的历史会话（属性表外键级联自动清理）
DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME IS NULL;
