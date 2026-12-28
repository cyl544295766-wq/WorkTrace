-- For the standard Docker installation only. Adapt host and schema for other environments.
GRANT SELECT ON work_system.task_status_event TO 'wt_app'@'%';
GRANT SELECT, INSERT, UPDATE ON work_system.portal_task_request TO 'wt_app'@'%';
