package com.worktrace.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.worktrace.common.exception.BizException;
import com.worktrace.report.service.ReportService;
import com.worktrace.task.TaskScope;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.service.TaskService;
import com.worktrace.task.service.TaskTreeLocks;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WorkAssistant {
    private final TaskService tasks;
    private final TaskTreeLocks locks;
    private final ReportService reports;
    private final ObjectMapper json;
    private final Cache<String, Ticket> tickets = Caffeine.newBuilder()
            .maximumSize(2000).expireAfterWrite(Duration.ofMinutes(5)).build();
    private final Set<Long> active = ConcurrentHashMap.newKeySet();
    private final Cache<Long, Boolean> cooldown = Caffeine.newBuilder()
            .maximumSize(5000).expireAfterWrite(Duration.ofSeconds(2)).build();

    public WorkAssistant(TaskService tasks, TaskTreeLocks locks, ReportService reports, ObjectMapper json) {
        this.tasks=tasks;
        this.locks=locks;
        this.reports=reports;
        this.json=json;
    }

    private record Ticket(long user, String session, long parent, String scope, String title, int count) {}
    public record Preview(String ticket, List<String> titles) {}
    public record Choice(int index, String title) {}
    public record Source(long id, String title, String scope) {}
    public record Reply(String text, List<Source> sources, boolean partial) {}

    private static BizException invalid(String message) { return new BizException(400,message); }

    private JsonNode ask(long uid, String instruction, Object data) {
        if(!active.add(uid)) throw new BizException(429,"请等待上一次 AI 请求完成");
        try {
            if(cooldown.asMap().putIfAbsent(uid,true)!=null) throw new BizException(429,"请稍等两秒再试");
            String raw=reports.assist(instruction+"\n"+json.writeValueAsString(data));
            String body=raw.strip().replaceFirst("^\\x60{3}(?:json)?\\s*","").replaceFirst("\\s*\\x60{3}$","");
            JsonNode result=json.readTree(body);
            if(result==null||!result.isObject())throw invalid("模型未给出可用结果，请重试");
            return result;
        } catch(BizException e) {
            throw e;
        } catch(Exception e) {
            throw new BizException(503,"AI 暂不可用，请检查模型配置或稍后重试");
        } finally { active.remove(uid); }
    }

    public Preview split(long uid,String session,long parent,String scope,String goal) {
        var task=tasks.getOwned(uid,parent);
        if(task==null||!scope.equals(task.getTaskScope())) throw invalid("父任务已变化，请刷新");
        var result=ask(uid,"将目标拆成 2 至 8 个具体、可独立勾选的中文行动。每项只写标题，最多 60 字。返回 {\"titles\":[\"标题\"]}，不执行操作。",
                Map.of("父任务",task.getTitle(),"目标",goal));
        var array=result.path("titles");
        if(!array.isArray()||array.size()<2||array.size()>8) throw invalid("拆解结果不完整，请重新生成");
        Set<String> titles=new LinkedHashSet<>();
        for(var item:array) {
            if(!item.isTextual()||!titles.add(title(item.asText()))) throw invalid("子任务格式有误或重复，请重新生成");
        }
        String key=UUID.randomUUID().toString();
        tickets.put(key,new Ticket(uid,session,parent,scope,task.getTitle(),titles.size()));
        return new Preview(key,List.copyOf(titles));
    }

    private static String title(String value) {
        if(value==null||value.isBlank()||value.strip().length()>100||value.chars().anyMatch(Character::isISOControl))
            throw invalid("子任务标题须为 1 至 100 字的单行文字");
        return value.strip();
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public List<Long> confirm(long uid,String session,String key,List<Choice> choices,boolean confirmed) {
        Ticket ticket=tickets.getIfPresent(key);
        if(ticket==null||ticket.user!=uid||!ticket.session.equals(session)||!confirmed)
            throw invalid("请检查预览、登录状态及确认选项，已提交的方案请刷新核对");
        if(choices==null||choices.isEmpty()||choices.size()>ticket.count)throw invalid("请选择子任务");
        Set<Integer> indices=new HashSet<>();
        Set<String> titles=new LinkedHashSet<>();
        for(Choice choice:choices) {
            if(choice==null||choice.index<0||choice.index>=ticket.count||!indices.add(choice.index)
                    ||!titles.add(title(choice.title))) throw invalid("选项无效或标题重复");
        }
        if(!tickets.asMap().remove(key,ticket))throw invalid("该方案已提交，请刷新核对");
        var parent=locks.lockTree(uid,ticket.parent);
        if(parent==null||!ticket.scope.equals(parent.getTaskScope())||!ticket.title.equals(parent.getTitle()))
            throw invalid("父任务已变化，请重新生成");
        List<Long> ids=new ArrayList<>();
        for(String name:titles) {
            var child=tasks.create(uid,new TaskCreateReq(name,null,0,0,null,null,
                    ticket.parent,null,null,ticket.scope));
            ids.add(child.getId());
        }
        return ids;
    }

    public Reply follow(long uid,long id,String question,String selection) {
        var report=reports.getOwnedReport(uid,id);
        if(report==null)throw new BizException(404,"报告不存在或无权访问");
        boolean rewrite=selection!=null;
        if(rewrite&&selection.isBlank())throw invalid("请先选中要改写的内容");
        if(!rewrite&&question.isBlank())throw invalid("请输入想了解的进展");
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("要求",question);
        Map<Long,Source> sources=new LinkedHashMap<>();
        boolean partial=false;
        String instruction;
        if(rewrite) {
            data.put("选区",selection);
            instruction="仅改写选区，保留事实、数字和 Markdown 结构，不能添加事实。返回 {\"text\":\"替换文字\"}，不要附解释。";
        } else {
            String scope=TaskScope.normalize(report.getTaskScope());
            var rows=reports.sourceTasks(uid,report);
            String content=report.getContent();
            partial=rows.size()>80||content.length()>12000;
            data.put("报告",content.substring(0,Math.min(content.length(),12000)));
            data.put("范围",scope);
            data.put("周期",report.getStartDate()+" 至 "+report.getEndDate());
            for(var row:rows.stream().limit(80).toList())
                sources.put(row.getId(),new Source(row.getId(),row.getTitle(),scope));
            var logs=reports.sourceLogs(uid,report,List.copyOf(sources.keySet()));
            partial|=logs.size()>40||logs.stream().anyMatch(l->Objects.toString(l.getContent(),"").length()>240);
            data.put("周期任务",sources.values());
            data.put("周期跟进",logs.stream().limit(40).map(log->{
                String text=Objects.toString(log.getContent(),"");
                return Map.of("id",log.getTaskId(),"跟进",text.substring(0,Math.min(240,text.length())));
            }).toList());
            instruction="以报告为准回答问题，区分报告结论和跟进。只引用列表中有依据的任务，不猜测；证据不足要说明。返回 {\"text\":\"中文回答\",\"ids\":[对应任务数字ID]}。";
        }
        JsonNode result=ask(uid,instruction,data);
        String text=result.path("text").asText("");
        if(!result.path("text").isTextual()||text.isBlank()||text.length()>6000)throw invalid("没有可用结果，请重试");
        var current=reports.getOwnedReport(uid,id);
        if(current==null||!Objects.equals(current.getContent(),report.getContent()))throw invalid("报告已变更，请重新打开");
        Set<Source> cited=new LinkedHashSet<>();
        if(!rewrite)for(JsonNode item:result.path("ids")){
            Source source=sources.get(item.asLong(-1));
            if(source!=null&&!cited.contains(source)){
                var latest=tasks.getOwned(uid,source.id);
                if(latest!=null&&source.scope.equals(latest.getTaskScope())&&source.title.equals(latest.getTitle()))cited.add(source);
            }
        }
        return new Reply(text,List.copyOf(cited),partial);
    }
}
