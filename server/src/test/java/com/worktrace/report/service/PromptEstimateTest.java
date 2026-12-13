package com.worktrace.report.service;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A6（第四节）：Prompt Token 估算与 Unicode 边界——按码点迭代、Emoji 固定 4 Token 不再除 4、
 * 长文本不溢出、{@code clip()} 不拆 UTF-16 代理对。估算为近似值，**不声称一定 ≥ 真实 Token**，
 * 独立字符硬限制（PROMPT_CHAR_HARD_LIMIT）另行兜底。纯单测，不依赖数据库。
 */
class PromptEstimateTest {

    /** 独立评审 reviewEmoji 移植：单个 Emoji 必须估 4 Token（旧实现 other+=4 再 ÷4 只得 1） */
    @Test
    void reviewEmojiSingleEmojiEstimatesFourTokens() {
        assertEquals(4, ReportService.estimateTokens("😀"), "单个 Emoji = 4 Token（禁止再除以 4）");
    }

    @Test
    void nullAndEmptyAreZero() {
        assertEquals(0, ReportService.estimateTokens(null));
        assertEquals(0, ReportService.estimateTokens(""));
    }

    @Test
    void hundredConsecutiveEmojiEqualFourHundred() {
        assertEquals(400, ReportService.estimateTokens("😀".repeat(100)), "100 连续 Emoji = 400 Token");
    }

    @Test
    void cjkAndEmojiMixExact() {
        // 中文 2 码点 = 2 Token；😀 = 4 Token；合计 6
        assertEquals(6, ReportService.estimateTokens("中文😀"));
        // 全角标点（，。）属 CJK 区段，各 1 Token
        assertEquals(4, ReportService.estimateTokens("你好，。"));
    }

    @Test
    void asciiDigitsPunctUseQuarterRounding() {
        // 4 个 ASCII = 1 Token
        assertEquals(1, ReportService.estimateTokens("abcd"));
        // 5 个 ASCII = ceil(5/4) = 2
        assertEquals(2, ReportService.estimateTokens("abcde"));
        // 英文单词 + 数字 + 半角标点：28 字符 → ceil(28/4)=7
        assertEquals(7, ReportService.estimateTokens("The quick brown fox 1234567!"));
        // 纯数字
        assertEquals(1, ReportService.estimateTokens("1234"));
    }

    @Test
    void rareHanInSupplementaryPlaneCountsAsOne() {
        // U+20000（𠀀，CJK 扩展 B，代理对码点）= 1 Token
        assertEquals(1, ReportService.estimateTokens("\uD840\uDC00"));
        // 罕见汉字与常见汉字同口径
        assertEquals(3, ReportService.estimateTokens("𠀀中A"));
    }

    @Test
    void combinedEmojiWithZwjCountsEachCodePoint() {
        // 家庭 emoji 👨‍👩‍👧‍👦 = 4 个表意 + 3 个 ZWJ = 7 码点，全部命中 Emoji 区段 → 28 Token
        String family = "👨‍👩‍👧‍👦";
        assertEquals(28, ReportService.estimateTokens(family), "ZWJ 组合序列按码点计 4 Token/个");
        // 变体选择符 VS16（️）同样按 Emoji 计
        assertEquals(8, ReportService.estimateTokens("❤️"));
    }

    @Test
    void longUnicodeAccumulationNoOverflowNoNegative() {
        // 100 万中文码点 = 100 万 Token（long 納 int，不溢出、不为负）
        assertEquals(1_000_000, ReportService.estimateTokens("中".repeat(1_000_000)));
        // 100 万 Emoji = 400 万 Token
        assertEquals(4_000_000, ReportService.estimateTokens("😀".repeat(1_000_000)));
        // 混合超长：正数且与逐段之和一致
        String mix = "汉".repeat(500_000) + "😀".repeat(250_000);
        int est = ReportService.estimateTokens(mix);
        assertEquals(500_000 + 4L * 250_000, est);
        assertTrue(est > 0);
    }

    @Test
    void clipDoesNotSplitSurrogatePairs() throws Exception {
        Method clip = ReportService.class.getDeclaredMethod("clip", String.class, int.class);
        clip.setAccessible(true);
        // 边界恰好落在代理对中间：末字符是高位代理 → 回退一格
        String s = "ab😀cd"; // a b [😀=2] c d → 长度 5，index2 是高位代理
        String r2 = (String) clip.invoke(null, s, 3); // end=3 → charAt(2)=高位代理 → 回退到 2
        assertEquals("ab…", r2);
        assertFalse(Character.isHighSurrogate(r2.charAt(r2.length() - 2)),
                "截断点前不得留下孤立高位代理");
        // 不拆对时结果可正常解码（无替换字符）
        assertEquals(-1, r2.indexOf('\uFFFD'));
        // 边界正好在完整码点后：不回退
        String r4 = (String) clip.invoke(null, s, 4); // a b 😀(占2) → end=4 落在 c 前
        assertEquals("ab😀…", r4);
        // 短于上限原样返回（strip 后）
        assertEquals("ab", (String) clip.invoke(null, "  ab  ", 10));
        // null → 空串
        assertEquals("", (String) clip.invoke(null, null, 10));
    }

    @Test
    void clipCollapsesWhitespaceAndEnforcesMax() throws Exception {
        Method clip = ReportService.class.getDeclaredMethod("clip", String.class, int.class);
        clip.setAccessible(true);
        String r = (String) clip.invoke(null, "  a\n\tb  c  ", 100);
        assertEquals("a b c", r, "空白压平");
        String longStr = "x".repeat(50);
        String clipped = (String) clip.invoke(null, longStr, 10);
        assertEquals(11, clipped.length(), "10 字符 + 省略号");
    }

    /**
     * 估算口径与实现一致（application.yml 注释所声明的规则）：
     * 不声称估算恒 ≥ 真实 Token；字符硬限制独立存在。
     */
    @Test
    void estimatorDoesNotClaimGreaterThanRealTokenGuarantee() throws Exception {
        java.lang.reflect.Field hard = ReportService.class.getDeclaredField("PROMPT_CHAR_HARD_LIMIT");
        hard.setAccessible(true);
        assertEquals(250_000, hard.getInt(null), "独立字符硬限制必须存在且为 250000");
        // 估算方向性检查：中文略保守（≥ 字符数）、英文不为 0
        assertTrue(ReportService.estimateTokens("中文测试") >= 4);
        assertTrue(ReportService.estimateTokens("hello world") > 0);
    }
}
