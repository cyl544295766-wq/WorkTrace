package com.worktrace.assistant;

import com.worktrace.auth.dto.LoginUser;
import com.worktrace.common.api.Result;
import com.worktrace.common.exception.BizException;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/assistant")
public class AssistantController {
    private final WorkAssistant assistant;
    public AssistantController(WorkAssistant assistant) { this.assistant=assistant; }

    private long owner(HttpSession session) {
        LoginUser user=(LoginUser)session.getAttribute(LoginUser.SESSION_KEY);
        if(user==null) throw new BizException(401,"请重新登录");
        return user.getId();
    }

    public record Goal(@Positive long parent, @NotBlank String scope, @NotBlank @Size(max=500) String goal) {}
    public record Batch(@NotBlank String ticket, @NotEmpty @Size(max=8) List<WorkAssistant.Choice> choices, boolean confirmed) {}
    public record Question(@Positive long reportId,@NotNull @Size(max=500) String question,@Size(max=4000) String selection) {}

    @PostMapping("/split")
    public Result<WorkAssistant.Preview> split(@Valid @RequestBody Goal input,HttpSession session) {
        return Result.ok(assistant.split(owner(session),session.getId(),input.parent,input.scope,input.goal));
    }
    @PostMapping("/confirm")
    public Result<List<Long>> confirm(@Valid @RequestBody Batch input,HttpSession session) {
        return Result.ok(assistant.confirm(owner(session),session.getId(),input.ticket,input.choices,input.confirmed));
    }
    @PostMapping("/report")
    public Result<WorkAssistant.Reply> report(@Valid @RequestBody Question input,HttpSession session) {
        return Result.ok(assistant.follow(owner(session),input.reportId,input.question,input.selection));
    }
}
