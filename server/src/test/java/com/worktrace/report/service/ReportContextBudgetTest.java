package com.worktrace.report.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.worktrace.common.exception.BizException;
import com.worktrace.report.mapper.BizReportMapper;
import com.worktrace.task.mapper.BizTaskLogMapper;
import com.worktrace.task.mapper.BizTaskMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A6（第七节）：模型上下文容量与统一最终请求预算——
 * 有效输入预算 = min(报告类型输入预算, 模型上下文 − max(系统提示预留, 实际system估算) − 消息封装
 * − 本类型实际输出 max_tokens − 安全余量)（A6r3 统一 budgetFor 入口）；
 * 缺失/负数/过小/输出超容量/余量过大 → 明确业务错误（绝不扩大到超过模型容量）；
 * enforceFinalInputBudget(reportType, prompt) 双条件终检：用户 Prompt ≤ 实际用户输入预算，
 * 且完整 messages（system+prompt+封装+实际输出+余量）≤ 上下文——开销只计一次、不重复扣减。
 * 纯单测，不依赖数据库。
 */
class ReportContextBudgetTest {

    private static ReportService svc() {
        return new ReportService(mock(BizTaskMapper.class), mock(BizTaskLogMapper.class),
                mock(BizReportMapper.class), new ObjectMapper(), 1, 1);
    }

    private static void setField(ReportService s, String name, Object value) throws Exception {
        Field f = ReportService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(s, value);
    }

    private static int effective(ReportService s, String type) throws Exception {
        Method m = ReportService.class.getDeclaredMethod("effectiveInputBudget", String.class);
        m.setAccessible(true);
        try {
            return (int) m.invoke(s, type);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re; // 让 assertThrows 直接看到 BizException
            }
            throw e;
        }
    }

    /** 默认配置：生效预算 = min(48000, 65536−64−32−800−1024=63616) = 48000 */
    @Test
    void defaultContextYieldsTypeBudget() throws Exception {
        assertEquals(48_000, effective(svc(), "DAILY"));
        assertEquals(54_000, effective(svc(), "WEEKLY"));
        assertEquals(58_000, effective(svc(), "MONTHLY"));
    }

    /** 上下文被钳到 min(配置, 上限)：配置超大时不越过模型容量 */
    @Test
    void configuredBudgetClampedToContextCeiling() throws Exception {
        ReportService s = svc();
        setField(s, "promptInputBudgetDaily", 999_999);
        // 上限 = 65536−64−32−800−1024 = 63616
        assertEquals(63_616, effective(s, "DAILY"));
    }

    /** 模型上下文配置 0 / 负数 → 回退默认 65536（告警日志），不崩溃 */
    @Test
    void zeroOrNegativeContextFallsBackToDefault() throws Exception {
        ReportService a = svc();
        setField(a, "modelContextTokens", 0L);
        assertEquals(48_000, effective(a, "DAILY"));
        ReportService b = svc();
        setField(b, "modelContextTokens", -5L);
        assertEquals(48_000, effective(b, "DAILY"));
    }

    /** 上下文超大（Long.MAX_VALUE）：长整型运算不溢出，仍按 min 返回配置值 */
    @Test
    void hugeContextDoesNotOverflow() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", Long.MAX_VALUE);
        assertEquals(48_000, effective(s, "DAILY"));
    }

    /** 上下文过小（容纳不了最低开销 2000）→ 明确业务错误 400，绝不放宽 */
    @Test
    void tooSmallContextThrowsBusinessError() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 3_000L); // 3000−64−32−800−1024=1080 < 2000
        BizException ex = assertThrows(BizException.class, () -> effective(s, "DAILY"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("模型上下文配置过小"), ex.getMessage());
    }

    /** 输出 max_tokens 超出上下文容量 → 同样明确报错 */
    @Test
    void outputLargerThanContextThrows() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 500L); // 500−64−32−800−1024 < 0
        BizException ex = assertThrows(BizException.class, () -> effective(s, "DAILY"));
        assertEquals(400, ex.getCode());
    }

    /** 安全余量配置过大挤占全部空间 → 明确报错而非静默给 0 预算 */
    @Test
    void safetyMarginTooLargeThrows() throws Exception {
        ReportService s = svc();
        setField(s, "safetyMarginTokens", 70_000);
        BizException ex = assertThrows(BizException.class, () -> effective(s, "DAILY"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("模型上下文配置过小"), ex.getMessage());
    }

    /**
     * A6r4：配置 0/负数 → 回退类型默认（告警）；<b>正数但低于最低业务要求 → 明确拒绝</b>。
     * 原断言「50 钳制为 2000」要求把用户配置自动放大，与验收冲突——改为更严格的
     * 异常断言：业务异常 + 错误码 400 + 文案说明预算过低 + 未产生任何报告落库（预算校验
     * 位于 buildPrompt 首行、先于一切数据准备与下游调用；AI 上游为 0 由 ReportSseFlowTest
     * 真实 HTTP 用例核验）。
     */
    @Test
    void invalidInputBudgetFallsBackButTinyPositiveRejected() throws Exception {
        // 0/负数 → 三类型均回退安全默认（配置缺失场景由 defaultContextYieldsTypeBudget 覆盖）
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        String[] fields = {"promptInputBudgetDaily", "promptInputBudgetWeekly", "promptInputBudgetMonthly"};
        int[] defaults = {48_000, 54_000, 58_000};
        for (int i = 0; i < types.length; i++) {
            ReportService zero = svc();
            setField(zero, fields[i], 0);
            assertEquals(defaults[i], effective(zero, types[i]), types[i] + " 配置 0 回退安全默认");
            ReportService neg = svc();
            setField(neg, fields[i], -5);
            assertEquals(defaults[i], effective(neg, types[i]), types[i] + " 负数配置回退安全默认");
        }

        // 正数低于 2000 → 拒绝，绝不自动放大
        BizReportMapper reportMapper = mock(BizReportMapper.class);
        ReportService tiny = new ReportService(mock(BizTaskMapper.class), mock(BizTaskLogMapper.class),
                reportMapper, new ObjectMapper(), 1, 1);
        setField(tiny, "promptInputBudgetDaily", 50);
        BizException ex = assertThrows(BizException.class, () -> effective(tiny, "DAILY"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("报告输入预算过小"), ex.getMessage());
        assertTrue(ex.getMessage().contains("2000"), "文案必须说明最低业务要求: " + ex.getMessage());
        org.mockito.Mockito.verifyNoInteractions(reportMapper);
    }

    /**
     * A6r4（auditExplicitBudget 单元口径）：用户明确配置的正数 1/100/1999 ——
     * 日/周/月三种类型一律拒绝（400 + 预算过小文案），生效值绝不被放大到 2000。
     */
    @Test
    void explicitPositiveBudgetBelowMinimumRejectedForAllTypes() throws Exception {
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        String[] fields = {"promptInputBudgetDaily", "promptInputBudgetWeekly", "promptInputBudgetMonthly"};
        int[] bads = {1, 100, 1_999};
        for (int i = 0; i < types.length; i++) {
            final String type = types[i];
            final String field = fields[i];
            for (int bad : bads) {
                ReportService s = svc();
                setField(s, field, bad);
                BizException ex = assertThrows(BizException.class,
                        () -> effective(s, type),
                        type + " 配置 " + bad + " 必须拒绝");
                assertEquals(400, ex.getCode(), type + "/" + bad);
                assertTrue(ex.getMessage().contains("报告输入预算过小"), ex.getMessage());
                assertTrue(ex.getMessage().contains("2000"), ex.getMessage());
            }
        }
    }

    /** A6r4：配置恰好等于最低业务要求 2000 → 正常生效（三类型）；2001 → 按实际配置生效 */
    @Test
    void explicitBudgetAtOrAboveMinimumAcceptedForAllTypes() throws Exception {
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        String[] fields = {"promptInputBudgetDaily", "promptInputBudgetWeekly", "promptInputBudgetMonthly"};
        for (int i = 0; i < types.length; i++) {
            ReportService at = svc();
            setField(at, fields[i], 2_000);
            assertEquals(2_000, effective(at, types[i]), types[i] + " 配置 2000 必须恰好生效");
            ReportService above = svc();
            setField(above, fields[i], 2_001);
            assertEquals(2_001, effective(above, types[i]), types[i] + " 配置 2001 按实际配置生效");
        }
    }

    /**
     * A6r4：模型可用输入容量边界（三类型按各自输出扣减）——
     * 可用 1999 → 拒绝（模型上下文配置过小）；可用恰好 2000 → 允许生效 2000。
     * 可用 = 上下文 − 64 − 32 − 输出(800/1600/2200) − 1024。
     */
    @Test
    void modelAvailableCapacityBoundaryForAllTypes() throws Exception {
        String[] types = {"DAILY", "WEEKLY", "MONTHLY"};
        long[] output = {800L, 1_600L, 2_200L};
        long overhead = 64 + 32 + 1_024; // 系统提示预留 + 消息封装 + 安全余量
        for (int i = 0; i < types.length; i++) {
            final String type = types[i];
            ReportService under = svc();
            setField(under, "modelContextTokens", 1_999 + overhead + output[i]);
            BizException ex = assertThrows(BizException.class, () -> effective(under, type),
                    type + " 可用 1999 必须拒绝");
            assertEquals(400, ex.getCode());
            assertTrue(ex.getMessage().contains("模型上下文配置过小"), ex.getMessage());

            ReportService exact = svc();
            setField(exact, "modelContextTokens", 2_000 + overhead + output[i]);
            assertEquals(2_000, effective(exact, type),
                    type + " 可用恰好 2000 必须允许且生效 2000");
        }
    }

    /** 终检通过：正常 Prompt（含 system 与消息封装）在上下文预算内 */
    @Test
    void enforceFinalInputBudgetAcceptsNormalPrompt() {
        ReportService s = svc();
        s.enforceFinalInputBudget("DAILY", "请根据以下任务数据生成日报。\n任务统计：共 3 条。");
    }

    /** 终检拒绝：完整 messages 超出模型上下文预算 → 400，且错误信息不含 Prompt 内容 */
    @Test
    void enforceFinalInputBudgetRejectsOversizedPrompt() {
        ReportService s = svc();
        String big = "敏感业务内容".repeat(30_000); // ≈180000 token > 输入预算 48000
        BizException ex = assertThrows(BizException.class,
                () -> s.enforceFinalInputBudget("DAILY", big));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("报告输入超出模型上下文预算"), ex.getMessage());
        assertFalse(ex.getMessage().contains("敏感业务内容"), "错误信息不得泄露 Prompt 内容");
    }

    /** 终检：模型上下文本身过小（连最低开销都装不下）→ 400 明确业务错误 */
    @Test
    void enforceFinalInputBudgetRejectsTinyContext() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 2_000L); // 2000−64−32−800−1024=80 < 2000
        BizException ex = assertThrows(BizException.class,
                () -> s.enforceFinalInputBudget("DAILY", "任意内容"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("模型上下文配置过小"), ex.getMessage());
    }

    /**
     * 终检按完整 messages 口径：system + prompt + 消息封装 都计入（只查 prompt 不够严）。
     * A6r3 签名适配：原单参调用改 MONTHLY——原用例的 2680 边界本就按月报输出 2200 推算，
     * 业务场景与验收目的（开销计入、2700 拒 / 2000 过）原样保留。
     */
    @Test
    void enforceFinalInputBudgetCountsSystemAndMessageOverhead() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 6_000L);
        // cap = 6000−64−32−2200−1024 = 2680；est(userPrompt) = 2700 > 2680 → 拒绝
        String prompt = "中".repeat(2_700);
        assertThrows(BizException.class, () -> s.enforceFinalInputBudget("MONTHLY", prompt));
        // 同口径 2000 ≤ 2680 → 通过
        s.enforceFinalInputBudget("MONTHLY", "中".repeat(2_000));
    }

    /**
     * A6r3（对应 auditDailyContext 的口径修复）：系统提示与消息封装只扣一次——
     * 日报 6000 上下文可用用户输入 = 6000−max(64, system估算)−32−800−1024 = 4080；
     * 恰好 4080 的 Prompt 必须通过（若系统提示被重复扣减则会被误拒），
     * 4081 超出 1 Token 必须拒绝（证明开销确实计入且只计一次）。
     */
    @Test
    void enforceFinalInputBudgetCountsOverheadExactlyOnce() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 6_000L);
        // 可用 = 6000 − 64 − 32 − 800 − 1024 = 4080（系统提示预留64 > 实际估算≈28 → 取64）
        s.enforceFinalInputBudget("DAILY", "中".repeat(4_080)); // 恰好用满 → 通过
        BizException ex = assertThrows(BizException.class,
                () -> s.enforceFinalInputBudget("DAILY", "中".repeat(4_081)));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("报告输入超出模型上下文预算"), ex.getMessage());
    }

    /**
     * A6r3：日报/周报/月报输出预算差异必须传导到可用输入预算——
     * 同一 6000 上下文：日报 4080、周报 3280、月报 2680（差值恰为输出差 800/600），
     * 证明准备与终检按本类型实际 max_tokens 计算，不再统一按月报 2200。
     */
    @Test
    void outputBudgetDiffersPerReportTypeInContextMath() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 6_000L);
        int daily = effective(s, "DAILY");
        int weekly = effective(s, "WEEKLY");
        int monthly = effective(s, "MONTHLY");
        assertEquals(4_080, daily, "6000−64−32−800−1024");
        assertEquals(3_280, weekly, "6000−64−32−1600−1024");
        assertEquals(2_680, monthly, "6000−64−32−2200−1024");
        assertEquals(800, daily - weekly, "日报与周报可用预算差 = 输出差 800");
        assertEquals(600, weekly - monthly, "周报与月报可用预算差 = 输出差 600");
    }

    /**
     * A6r3：完整 messages 恰好达到上下文上限必须通过、超出 1 Token 必须拒绝。
     * 系统提示预留置 0 → 预算按实际 system 估算扣，两条校验（用户预算 / 完整 messages）
     * 在同一边界对齐，可精确命中 total == context。
     */
    @Test
    void fullMessagesExactlyAtContextLimitAndOneTokenOver() throws Exception {
        ReportService s = svc();
        setField(s, "modelContextTokens", 6_000L);
        setField(s, "systemPromptOverheadTokens", 0); // 预留0 → 取实际 system 估算
        int sysEst = ReportService.estimateTokens(ReportService.SYSTEM_PROMPT);
        int n = 6_000 - sysEst - 32 - 800 - 1_024; // 完整 messages 恰好 = 6000
        assertTrue(n > 2_000, "构造的边界 Prompt 必须高于最低输入预算");
        s.enforceFinalInputBudget("DAILY", "中".repeat(n)); // total == context → 通过
        BizException ex = assertThrows(BizException.class,
                () -> s.enforceFinalInputBudget("DAILY", "中".repeat(n + 1))); // 超 1 Token → 拒绝
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("报告输入超出模型上下文预算"), ex.getMessage());
    }

    /** A6r3：非法/极端配置——系统开销超上下文、负数开销与余量（负数不得反向放大预算）、极大上下文 */
    @Test
    void illegalAndExtremeConfigsHandledSafely() throws Exception {
        // 系统提示预留 > 上下文 → 明确业务错误
        ReportService over = svc();
        setField(over, "systemPromptOverheadTokens", 70_000);
        BizException ex = assertThrows(BizException.class, () -> effective(over, "DAILY"));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("模型上下文配置过小"), ex.getMessage());

        // 负数消息封装/安全余量 → 钳为 0，与显式置 0 等价（负数绝不反向放大预算）
        ReportService neg = svc();
        setField(neg, "messageOverheadTokens", -50);
        setField(neg, "safetyMarginTokens", -100);
        ReportService explicit = svc();
        setField(explicit, "messageOverheadTokens", 0);
        setField(explicit, "safetyMarginTokens", 0);
        assertEquals(effective(explicit, "DAILY"), effective(neg, "DAILY"),
                "负数开销/余量必须钳为 0（与显式 0 等价，不反向放大）");

        // 极大上下文 + 极大配置 → long 运算不溢出，仍由 min 钳到配置值
        ReportService huge = svc();
        setField(huge, "modelContextTokens", Long.MAX_VALUE);
        setField(huge, "promptInputBudgetDaily", Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE, effective(huge, "DAILY"), "溢出安全：min(配置, 可用) 不为负/不绕回");
    }
}
