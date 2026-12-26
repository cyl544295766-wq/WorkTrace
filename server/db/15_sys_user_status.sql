-- 15: sys_user 账号状态与最近登录（跨系统管理后台需要）
-- status: 1=正常 0=禁用。禁用时清 SPRING_SESSION 使旧 Cookie 立即失效。
-- last_login: 最近登录时间（登录成功时更新）。
-- 注意：不要命名 deleted（MyBatis-Plus 全局逻辑删除会误判）。
-- 执行方式：root/DBA 手工执行（wt_app 无 ALTER 权限）。

SET @col_exists = (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'status');
SET @sql = IF(@col_exists = 0,
  'ALTER TABLE sys_user ADD COLUMN status TINYINT(1) NOT NULL DEFAULT 1 COMMENT ''1=正常 0=禁用''',
  'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists2 = (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'last_login');
SET @sql2 = IF(@col_exists2 = 0,
  'ALTER TABLE sys_user ADD COLUMN last_login DATETIME(3) NULL COMMENT ''最近登录时间''',
  'SELECT 1');
PREPARE stmt2 FROM @sql2; EXECUTE stmt2; DEALLOCATE PREPARE stmt2;
