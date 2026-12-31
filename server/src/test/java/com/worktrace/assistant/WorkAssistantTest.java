package com.worktrace.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.worktrace.common.exception.BizException;
import com.worktrace.report.entity.BizReport;
import com.worktrace.report.service.ReportService;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.entity.BizTask;
import com.worktrace.task.service.TaskService;
import com.worktrace.task.service.TaskTreeLocks;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkAssistantTest {
    final TaskService tasks=mock(TaskService.class);
    final TaskTreeLocks locks=mock(TaskTreeLocks.class);
    final ReportService reports=mock(ReportService.class);
    final WorkAssistant assistant=new WorkAssistant(tasks,locks,reports,new ObjectMapper());
    final List<WorkAssistant.Choice> picks=List.of(new WorkAssistant.Choice(1,"修订标题"));
    BizTask task(){
        BizTask t=new BizTask();
        t.setId(9L);
        t.setTitle("新版发布");
        t.setTaskScope("PERSONAL");
        when(tasks.getOwned(1L,9L)).thenReturn(t);
        when(locks.lockTree(1L,9L)).thenReturn(t);
        return t;
    }
    String preview(){
        task();
        when(reports.assist(anyString())).thenReturn("{\"titles\":[\"测试\",\"上线\"]}");
        return assistant.split(1,"s",9,"PERSONAL","目标").ticket();
    }
    @Test void previewThenOneConfirmedWrite(){
        String key=preview();
        assertThrows(BizException.class,()->assistant.confirm(1,"s",key,picks,false));
        assertThrows(BizException.class,()->assistant.confirm(2,"s",key,picks,true));
        assertThrows(BizException.class,()->assistant.confirm(1,"other",key,picks,true));
        assertThrows(BizException.class,()->assistant.confirm(1,"s",key,List.of(picks.get(0),picks.get(0)),true));
        verify(tasks,never()).create(any(),any());
        BizTask created=new BizTask();
        created.setId(11L);
        when(tasks.create(any(),any())).thenReturn(created);
        assertEquals(List.of(11L),assistant.confirm(1,"s",key,picks,true));
        verify(tasks).create(1L,new TaskCreateReq("修订标题",null,0,0,null,null,9L,null,null,"PERSONAL"));
        assertThrows(BizException.class,()->assistant.confirm(1,"s",key,picks,true));
    }
    @Test void movedParentCannotReceiveChildren(){
        String key=preview();
        task().setTaskScope("COMPANY");
        assertThrows(BizException.class,()->assistant.confirm(1,"s",key,picks,true));
        verify(tasks,never()).create(any(),any());
    }
    BizReport report(){
        BizReport r=new BizReport();
        r.setContent("仅报告正文");
        r.setTaskScope("PERSONAL");
        when(reports.getOwnedReport(1L,2L)).thenReturn(r);
        return r;
    }
    @Test void sourcesLimitedToOwnedPeriod(){
        var report=report();
        var owned=task();
        when(reports.sourceTasks(1L,report)).thenReturn(List.of(owned));
        when(reports.assist(anyString())).thenReturn("{\"text\":\"答复\",\"ids\":[9,9,45]}");
        var reply=assistant.follow(1,2,"进展",null);
        assertEquals(List.of(new WorkAssistant.Source(9,"新版发布","PERSONAL")),reply.sources());
        verify(tasks,never()).getOwned(1L,45L);
    }
    @Test void rewriteSharesOnlySelection(){
        report();
        when(reports.assist(anyString())).thenReturn("{\"text\":\"新版\"}");
        assertEquals("新版",assistant.follow(1,2,"精简","选中段落").text());
        verify(reports).assist(argThat(s->s.contains("选中段落")&&!s.contains("仅报告正文")));
        verify(reports,never()).sourceTasks(any(),any());
    }
    @Test void noForeignData(){
        assertThrows(BizException.class,()->assistant.follow(2,2,"问题",null));
        assertThrows(BizException.class,()->assistant.split(2,"s",9,"PERSONAL","目标"));
        verify(reports,never()).assist(any());
    }
}
