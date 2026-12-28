-- Run as DBA in the WorkTrace schema before enabling portal actions.
CREATE TABLE IF NOT EXISTS portal_task_request (
 user_id BIGINT NOT NULL, request_id CHAR(36) NOT NULL, task_id BIGINT,
 title VARCHAR(100) NOT NULL, content VARCHAR(255) NOT NULL,
 PRIMARY KEY(user_id,request_id),
 FOREIGN KEY(user_id) REFERENCES sys_user(id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS task_status_event (
 event_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 user_id BIGINT NOT NULL, task_id BIGINT NOT NULL, task_scope VARCHAR(16) NOT NULL,
 title VARCHAR(100) NOT NULL, old_status INT, status INT NOT NULL,
 changed_at DATETIME(3) NOT NULL, INDEX(user_id,changed_at,event_id),
 FOREIGN KEY(task_id) REFERENCES biz_task(id) ON DELETE CASCADE
) ENGINE=InnoDB;
CREATE TRIGGER IF NOT EXISTS wt_task_created AFTER INSERT ON biz_task FOR EACH ROW
 INSERT INTO task_status_event(user_id,task_id,task_scope,title,old_status,status,changed_at)
 VALUES(NEW.user_id,NEW.id,NEW.task_scope,NEW.title,NULL,NEW.status,UTC_TIMESTAMP(3)+INTERVAL 8 HOUR);
CREATE TRIGGER IF NOT EXISTS wt_task_status AFTER UPDATE ON biz_task FOR EACH ROW
 INSERT INTO task_status_event(user_id,task_id,task_scope,title,old_status,status,changed_at)
 SELECT NEW.user_id,NEW.id,NEW.task_scope,NEW.title,OLD.status,NEW.status,UTC_TIMESTAMP(3)+INTERVAL 8 HOUR
 WHERE NEW.status<>OLD.status;
