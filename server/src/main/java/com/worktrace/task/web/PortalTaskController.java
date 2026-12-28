package com.worktrace.task.web;

import com.worktrace.auth.dto.LoginUser;
import com.worktrace.common.api.Result;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.service.TaskService;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/tasks")
public class PortalTaskController {
    private final JdbcTemplate jdbc;
    private final TaskService tasks;
    public PortalTaskController(JdbcTemplate jdbc, TaskService tasks) {
        this.jdbc = jdbc;
        this.tasks = tasks;
    }

    public record Command(@NotNull UUID requestId, @NotBlank @Size(max=100) String title,
                          @NotNull @Size(max=255) String content, @NotNull @Pattern(regexp="PERSONAL") String taskScope) {}

    @PostMapping("/portal")
    @Transactional
    public Result<?> create(@Valid @RequestBody Command req, HttpSession session) {
        LoginUser user = (LoginUser) session.getAttribute(LoginUser.SESSION_KEY);
        if (user == null) return Result.fail(Result.UNAUTHORIZED, "请登录");
        var uid = user.getId();
        String key = req.requestId().toString();
        jdbc.update("INSERT INTO portal_task_request(user_id,request_id,title,content) VALUES(?,?,?,?) " +
                "ON DUPLICATE KEY UPDATE request_id=request_id", uid, key, req.title(), req.content());
        var row = jdbc.queryForMap("SELECT * FROM portal_task_request WHERE user_id=? AND request_id=? FOR UPDATE",uid,key);
        if (!req.title().equals(row.get("title")) || !req.content().equals(row.get("content")))
            return Result.fail(409, "请求内容不一致");
        if (row.get("task_id") != null) return Result.ok(Map.of("id", row.get("task_id")));
        var task = tasks.create(uid, new TaskCreateReq(req.title(),req.content(),null,null,null,null,null,null,null,"PERSONAL"));
        jdbc.update("UPDATE portal_task_request SET task_id=? WHERE user_id=? AND request_id=?",task.getId(),uid,key);
        return Result.ok(Map.of("id", task.getId()));
    }

    @GetMapping("/status-events")
    @Transactional(readOnly=true)
    public Result<?> events(@RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate from,
                            @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate to,
                            @RequestParam int page, HttpSession session) {
        LoginUser user = (LoginUser) session.getAttribute(LoginUser.SESSION_KEY);
        if (user == null) return Result.fail(Result.UNAUTHORIZED, "请登录");
        if (page<1 || to.isBefore(from) || to.isAfter(from.plusDays(365))) return Result.fail(400,"日期或页码无效");
        var uid = user.getId();
        var until = to.plusDays(1);
        String where = " FROM task_status_event WHERE user_id=? AND changed_at>=? AND changed_at<?";
        var total = jdbc.queryForObject("SELECT COUNT(*)"+where,Long.class,uid,from,until);
        var rows = jdbc.queryForList("SELECT event_id AS id,task_id AS taskId,task_scope AS taskScope,title,status,old_status AS oldStatus," +
            "DATE_FORMAT(changed_at,'%Y-%m-%d %H:%i:%s.%f') AS changedAt"+where+
            " ORDER BY changed_at,event_id LIMIT 500 OFFSET ?",uid,from,until,500L*(page-1));
        return Result.ok(Map.of("records",rows,"total",total));
    }
}
