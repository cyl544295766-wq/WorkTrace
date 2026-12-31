package com.worktrace.report.web;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.worktrace.auth.dto.LoginUser;
import com.worktrace.common.api.Result;
import com.worktrace.common.exception.BizException;
import com.worktrace.common.idempotent.Idempotent;
import com.worktrace.report.dto.GenerateReportReq;
import com.worktrace.report.dto.ReportContentReq;
import com.worktrace.report.dto.ReportItemVO;
import com.worktrace.report.entity.BizReport;
import com.worktrace.report.service.ReportService;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * AI 报告生成接口。
 *
 * <p>从 <b>HttpSession</b> 取当前登录用户（user_id），调用 Service 生成并返回 Result。
 * 登录态由 {@code LoginInterceptor} 拦截 /api/**（登录除外）保障；这里再判空兜底。
 *
 * <ul>
 *   <li>POST /api/reports/generate —— 生成报告（body: 报告类型 + 起止日期），同步返回</li>
 *   <li>POST /api/reports/stream-generate —— SSE 流式生成（同参数），增量推送 Markdown</li>
 *   <li>PUT /api/reports/{id} —— 编辑保存报告正文（仅本人）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {

    private final ReportService reportService;

    /** SSE 连接超时（超时触发 onTimeout → Service 取消生成任务）。默认 5 分钟兜底，防连接被无限占用 */
    @Value("${report.sse.timeout-ms:300000}")
    private long sseTimeoutMs;

    public ReportController(ReportService reportService) {
        this.reportService = reportService;
    }

    /** 从会话取当前登录用户（拦截器已保证，此处防御性判空） */
    private LoginUser currentUser(HttpSession session) {
        return (LoginUser) session.getAttribute(LoginUser.SESSION_KEY);
    }

    /** POST /api/reports/generate —— 同步生成并保存 AI 报告（保留兼容；流式见 stream-generate） */
    @PostMapping("/generate")
    @Idempotent(key = "report-generate", expireSeconds = 20) // 同步调用耗时长，锁覆盖整个生成过程防连点
    public Result<BizReport> generate(@Valid @RequestBody GenerateReportReq req, HttpSession session) {
        LoginUser user = currentUser(session);
        if (user == null) {
            return Result.fail(Result.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (req.endDate().isBefore(req.startDate())) {
            return Result.fail(Result.BAD_REQUEST, "结束日期不能早于开始日期");
        }
        try {
            return Result.ok(reportService.generateAndSaveReport(user.getId(), req));
        } catch (BizException e) {
            // 生成冷却等业务异常：原样透传（GlobalExceptionHandler 对返回值路径不生效）
            return Result.fail(e.getCode(), e.getMessage());
        } catch (Exception e) {
            // 大模型调用失败 / 配置缺失 / 响应不可解析，统一包成业务错误返回
            return Result.fail(Result.SERVER_ERROR, "报告生成失败: " + e.getMessage());
        }
    }

    /** POST /api/reports/stream-generate —— SSE 流式生成（每块 Markdown 实时推送，结束落库） */
    @PostMapping("/stream-generate")
    public SseEmitter streamGenerate(@Valid @RequestBody GenerateReportReq req, HttpSession session) {
        // 连接超时兜底（默认 5 分钟，可配 report.sse.timeout-ms）；超时触发 Service 侧取消生成任务
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        emitter.onTimeout(emitter::complete);

        LoginUser user = currentUser(session);
        if (user == null) {
            ReportService.sendErrorEvent(emitter, "未登录或会话已过期");
            return emitter;
        }
        if (req.endDate().isBefore(req.startDate())) {
            ReportService.sendErrorEvent(emitter, "结束日期不能早于开始日期");
            return emitter;
        }
        try {
            // 生成冷却（30s）在 service 同步段抛出：必须转成 SSE error 事件，
            // 不能落全局异常处理器（它对 SSE 请求会返回 JSON body，前端 fetch 会解析失败）
            reportService.streamGenerateReport(user.getId(), req, emitter);
        } catch (BizException e) {
            ReportService.sendErrorEvent(emitter, e.getMessage());
        }
        return emitter;
    }

    /** PUT /api/reports/{id} —— 编辑保存报告正文（仅本人；归属/类型/日期不可改） */
    @PutMapping("/{id}")
    public Result<BizReport> updateContent(@PathVariable Long id,
                                           @Valid @RequestBody ReportContentReq req,
                                           HttpSession session) {
        LoginUser user = currentUser(session);
        if (user == null) {
            return Result.fail(Result.UNAUTHORIZED, "未登录或会话已过期");
        }
        BizReport report = req.expected()==null
                ? reportService.updateContent(user.getId(), id, req.content())
                : reportService.saveIfUnchanged(user.getId(), id, req.content(), req.expected());
        if (report == null) {
            return Result.fail(Result.NOT_FOUND, "报告不存在或无权操作");
        }
        return Result.ok(report);
    }

    /** GET /api/reports/page —— 当前用户的历史报告记录（分页，按创建时间倒序） */
    @GetMapping("/page")
    public Result<Page<ReportItemVO>> page(
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "10") long size,
            HttpSession session) {
        LoginUser user = currentUser(session);
        if (user == null) {
            return Result.fail(Result.UNAUTHORIZED, "未登录或会话已过期");
        }
        return Result.ok(reportService.pageReports(user.getId(),
                Math.max(page, 1), Math.min(Math.max(size, 1), 100)));
    }

    /** GET /api/reports/{id} —— 查看报告全文（仅本人） */
    @GetMapping("/{id}")
    public Result<BizReport> detail(@PathVariable Long id, HttpSession session) {
        LoginUser user = currentUser(session);
        if (user == null) {
            return Result.fail(Result.UNAUTHORIZED, "未登录或会话已过期");
        }
        BizReport report = reportService.getOwnedReport(user.getId(), id);
        if (report == null) {
            return Result.fail(Result.NOT_FOUND, "报告不存在或无权操作");
        }
        return Result.ok(report);
    }

    /** DELETE /api/reports/{id} —— 删除报告记录（仅本人，物理删除） */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id, HttpSession session) {
        LoginUser user = currentUser(session);
        if (user == null) {
            return Result.fail(Result.UNAUTHORIZED, "未登录或会话已过期");
        }
        if (!reportService.deleteReport(user.getId(), id)) {
            return Result.fail(Result.NOT_FOUND, "报告不存在或无权操作");
        }
        return Result.ok();
    }
}
