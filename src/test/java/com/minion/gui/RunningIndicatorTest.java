package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import com.minion.core.llm.LlmException;
import org.junit.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.*;

/** RunningIndicator 纯逻辑测试：文案池随机、压缩态优先级（组件本体需 FX toolkit，动画不单测） */
public class RunningIndicatorTest {

    /** 轮换文案随机选择：多次取样全部落在池内 */
    @Test
    public void pickText_staysInPool() {
        Random rnd = new Random(42);
        Set<String> pool = new HashSet<String>();
        for (String s : RunningIndicator.ROTATING_TEXTS) pool.add(s);
        for (int i = 0; i < 200; i++) {
            assertTrue("随机文案必须在池内: " + RunningIndicator.pickText(rnd),
                    pool.contains(RunningIndicator.pickText(rnd)));
        }
    }

    /** 池内恰有两个轮换文案（需求：正在加载中/可随时补充信息） */
    @Test
    public void rotatingPool_hasTwoEntries() {
        assertEquals(2, RunningIndicator.ROTATING_TEXTS.length);
        assertEquals("正在加载中...", RunningIndicator.ROTATING_TEXTS[0]);
        assertEquals("可随时补充信息...", RunningIndicator.ROTATING_TEXTS[1]);
    }

    /** 压缩中固定显示压缩文案，不参与轮换 */
    @Test
    public void displayText_compressingOverrides() {
        assertEquals("上下文压缩中...", RunningIndicator.COMPRESSING_TEXT);
        assertEquals("上下文压缩中...", RunningIndicator.displayText(true, "正在加载中..."));
        assertEquals("正在加载中...", RunningIndicator.displayText(false, "正在加载中..."));
    }

    /** 重试文案：冻结基础文案 + 429 限流后缀（明确限流，不显示错误体） */
    @Test
    public void retryText_429_noBody() {
        assertEquals("正在加载中...(429限流，重试第3次)",
                RunningIndicator.retryText(RetryProgress.of(3, 429, null), "正在加载中..."));
        assertEquals("可随时补充信息...(429限流，重试第1次)",
                RunningIndicator.retryText(RetryProgress.of(1, 429, ""), "可随时补充信息..."));
    }

    /** 500 服务报错：附带服务返回的错误体 */
    @Test
    public void retryText_500_withBody() {
        assertEquals("正在加载中...(500服务报错，重试第2次{\"error\":\"boom\"})",
                RunningIndicator.retryText(RetryProgress.of(2, 500, "{\"error\":\"boom\"}"), "正在加载中..."));
    }

    /** 502 网关报错：附带错误体 */
    @Test
    public void retryText_502_withBody() {
        assertEquals("可随时补充信息...(502网关报错，重试第1次bad gateway)",
                RunningIndicator.retryText(RetryProgress.of(1, 502, "bad gateway"), "可随时补充信息..."));
    }

    /** 错误体截断：只显示前 200 字符（429/500/502 一致） */
    @Test
    public void retryText_bodyTruncatedAt200() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 250; i++) sb.append('x');
        String longBody = sb.toString();
        assertEquals(200, RunningIndicator.bodyPart(RetryProgress.of(1, 500, longBody)).length());
        assertEquals(200, RunningIndicator.bodyPart(RetryProgress.of(1, 429, longBody)).length());
        assertTrue(RunningIndicator.retryText(RetryProgress.of(1, 500, longBody), "正在加载中...")
                .contains(longBody.substring(0, 200)));
    }

    /** 未知错误码防御性显示；503/504 已纳入 500 类长重试 */
    @Test
    public void retryText_unknownCode_defensive() {
        assertEquals("503服务不可用", RunningIndicator.codeLabel(503));
        assertEquals("504网关超时", RunningIndicator.codeLabel(504));
        assertEquals("HTTP 599", RunningIndicator.codeLabel(599));
    }

    /** 网络超时：中文标签 + "："分隔 + 剥掉与标签重复的自带前缀 */
    @Test
    public void retryText_networkTimeout() {
        RetryProgress p = RetryProgress.ofNetwork(3, "网络超时", "请求超时：60 秒内未收到模型输出");
        assertEquals("正在加载中...(网络超时，重试第3次：60 秒内未收到模型输出)",
                RunningIndicator.retryText(p, "正在加载中..."));
    }

    /** 网络错误：剥 "网络错误: " 前缀 */
    @Test
    public void retryText_networkError() {
        RetryProgress p = RetryProgress.ofNetwork(7, "网络错误", "网络错误: Failed to connect to api.xx.com");
        assertEquals("可随时补充信息...(网络错误，重试第7次：Failed to connect to api.xx.com)",
                RunningIndicator.retryText(p, "可随时补充信息..."));
    }

    /** 半角冒号前缀同样剥除（okhttp 消息形态不一） */
    @Test
    public void stripNetworkPrefix_bothColonForms() {
        assertEquals("timeout", RunningIndicator.stripNetworkPrefix("请求超时: timeout"));
        assertEquals("timeout", RunningIndicator.stripNetworkPrefix("请求超时：timeout"));
        assertEquals("reset", RunningIndicator.stripNetworkPrefix("网络错误: reset"));
        assertEquals("裸消息", RunningIndicator.stripNetworkPrefix("裸消息"));
    }

    /** HTTP 类后缀不回归：响应体原样直拼，无 "：" 分隔 */
    @Test
    public void bodyPart_httpError_unchanged() {
        assertEquals("{\"e\":1}", RunningIndicator.bodyPart(RetryProgress.of(1, 500, "{\"e\":1}")));
        assertEquals("", RunningIndicator.bodyPart(RetryProgress.of(1, 429, null)));
    }

    /** 网络类详情同样截断 200 字符（"：" 不计入截断长度） */
    @Test
    public void bodyPart_networkTruncatedAt200() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 250; i++) sb.append('y');
        RetryProgress p = RetryProgress.ofNetwork(1, "网络错误", sb.toString());
        assertEquals(201, RunningIndicator.bodyPart(p).length());
        assertTrue(RunningIndicator.bodyPart(p).startsWith("："));
    }

    /** 带下次等待时长：文案追加「约 N 秒后重试」（毫秒向上取整到秒） */
    @Test
    public void retryText_withDelay_appendsWaitHint() {
        RetryProgress p = RetryProgress.from(2, LlmException.of(500, "{\"error\":\"boom\"}"), 30000);
        assertEquals("正在加载中...(500服务报错，重试第2次{\"error\":\"boom\"}，约 30 秒后重试)",
                RunningIndicator.retryText(p, "正在加载中..."));
        RetryProgress q = RetryProgress.from(1,
                new LlmException(LlmException.Type.RATE_LIMIT, "429", true), 5000);
        assertEquals("可随时补充信息...(429限流，重试第1次，约 5 秒后重试)",
                RunningIndicator.retryText(q, "可随时补充信息..."));
    }

    /** 不足 1 秒向上取整到 1 秒；无等待时长（<=0）不追加 */
    @Test
    public void delayPart_roundsUpAndSkipsZero() {
        assertEquals("，约 1 秒后重试",
                RunningIndicator.delayPart(RetryProgress.from(1, LlmException.of(429, null), 1)));
        assertEquals("", RunningIndicator.delayPart(RetryProgress.of(1, 429, null)));
    }

    /** 压缩期间的重试：基础文案取压缩固定文案（setRetryProgress 内 retryBase 选择），等待时长可见 */
    @Test
    public void retryText_duringCompressing_usesCompressingBase() {
        RetryProgress p = RetryProgress.from(1,
                new LlmException(LlmException.Type.EMPTY_RESPONSE, "空响应", true), 30000);
        assertEquals("上下文压缩中...(空响应，重试第1次，约 30 秒后重试)",
                RunningIndicator.retryText(p, RunningIndicator.COMPRESSING_TEXT));
    }

    /** 状态优先级：等待用户（隐藏）> 正在停止 > 压缩 > 轮换 */
    @Test
    public void statusText_stoppingOverridesCompressing() {
        assertEquals("正在停止...", RunningIndicator.STOPPING_TEXT);
        assertEquals("正在停止...", RunningIndicator.statusText(true, true, "正在加载中..."));
        assertEquals("正在停止...", RunningIndicator.statusText(true, false, "可随时补充信息..."));
        assertEquals("上下文压缩中...", RunningIndicator.statusText(false, true, "正在加载中..."));
        assertEquals("正在加载中...", RunningIndicator.statusText(false, false, "正在加载中..."));
    }

    /** 真实优先级链：停止高于重试（即使 retryBase 已冻结、压缩中） */
    @Test
    public void renderTextFor_stoppingBeatsRetry() {
        RetryProgress p = RetryProgress.of(2, 500, "{\"e\":1}");
        assertEquals("正在停止...", RunningIndicator.STOPPING_TEXT);
        assertEquals("正在停止...", RunningIndicator.renderTextFor(
                true, "正在加载中...", p, false, "可随时补充信息..."));
        assertEquals("正在停止...", RunningIndicator.renderTextFor(
                true, "正在加载中...", p, true, "正在加载中..."));
    }

    /** 非停止态且 retryBase 非空：返回重试文案（重试高于压缩；base 用冻结文案而非当前轮换文案） */
    @Test
    public void renderTextFor_retryBeatsCompressing() {
        RetryProgress p = RetryProgress.of(2, 500, "{\"e\":1}");
        assertEquals("正在加载中...(500服务报错，重试第2次{\"e\":1})",
                RunningIndicator.renderTextFor(false, "正在加载中...", p, false, "可随时补充信息..."));
        assertEquals("上下文压缩中...(429限流，重试第1次)",
                RunningIndicator.renderTextFor(false, RunningIndicator.COMPRESSING_TEXT,
                        RetryProgress.of(1, 429, null), true, "正在加载中..."));
    }

    /** 非停止、非重试：压缩固定文案优先，否则原样返回当前轮换文案 */
    @Test
    public void renderTextFor_compressingAndRotatingFallback() {
        assertEquals("上下文压缩中...",
                RunningIndicator.renderTextFor(false, null, null, true, "正在加载中..."));
        assertEquals("可随时补充信息...",
                RunningIndicator.renderTextFor(false, null, null, false, "可随时补充信息..."));
    }

    /** 可见性口径：等待用户与弹窗遮挡是独立隐藏原因，互不覆盖（resume 不得掀开等待用户态，
     *  setWaitingUser(false) 不得掀开弹窗遮挡） */
    @Test
    public void visibleFor_waitingUserAndModalIndependent() {
        assertTrue(RunningIndicator.visibleFor(true, false, false));
        assertFalse(RunningIndicator.visibleFor(true, true, false));  // 等待用户
        assertFalse(RunningIndicator.visibleFor(true, false, true));  // 弹窗遮挡
        assertFalse(RunningIndicator.visibleFor(true, true, true));   // 两者叠加
        assertFalse(RunningIndicator.visibleFor(false, false, false)); // 未运行
        assertFalse(RunningIndicator.visibleFor(false, false, true));
    }

    /** 可见性口径：弹窗遮挡（pausedByModal）也是独立隐藏原因——运行中且非等待用户时，
     *  遮挡置位仍隐藏，撤销遮挡即恢复显示（对应 setPausedByModal 的置位/复位；复位不得被丢弃） */
    @Test
    public void visibleFor_pausedByModalHidesUntilCleared() {
        assertTrue(RunningIndicator.visibleFor(true, false, false));   // 正常运行：显示
        assertFalse(RunningIndicator.visibleFor(true, false, true));   // 遮挡置位：即使 running && !waitingUser 也隐藏
        assertTrue(RunningIndicator.visibleFor(true, false, false));   // 遮挡复位：恢复显示
        assertFalse(RunningIndicator.visibleFor(true, false, true));   // 再次置位：重新隐藏
        assertFalse(RunningIndicator.visibleFor(true, true, false));   // 等待用户：单独即隐藏
        assertFalse(RunningIndicator.visibleFor(true, true, true));    // 两者叠加
        assertFalse(RunningIndicator.visibleFor(false, false, false)); // 未运行：无论遮挡与否均隐藏
        assertFalse(RunningIndicator.visibleFor(false, false, true));
    }

    /** 点击复制：返回完整 body 原文（超 200 字符不截断，与展示截断口径区分） */
    @Test
    public void copyText_returnsFullBody() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 250; i++) sb.append('z');
        String body = sb.toString();
        assertEquals(body, RunningIndicator.copyText(RetryProgress.of(2, 500, body)));
        assertEquals(250, RunningIndicator.copyText(RetryProgress.of(2, 500, body)).length());
        assertEquals("{\"error\":\"boom\"}", RunningIndicator.copyText(RetryProgress.of(1, 429, "{\"error\":\"boom\"}")));
    }

    /** 点击复制：复位态 / null / 空 body / 纯空白 body → null（不可点） */
    @Test
    public void copyText_nullForNoBody() {
        assertNull(RunningIndicator.copyText(null));
        assertNull(RunningIndicator.copyText(RetryProgress.none()));
        assertNull(RunningIndicator.copyText(RetryProgress.of(3, 429, null)));
        assertNull(RunningIndicator.copyText(RetryProgress.of(3, 429, "")));
        assertNull(RunningIndicator.copyText(RetryProgress.of(3, 429, "   ")));
    }

    /** 网络类错误：复制异常消息原文（完整原文，不剥离前缀） */
    @Test
    public void copyText_networkDetail() {
        RetryProgress p = RetryProgress.ofNetwork(3, "网络超时", "请求超时：60 秒内未收到模型输出");
        assertEquals("请求超时：60 秒内未收到模型输出", RunningIndicator.copyText(p));
    }

    /** v3：运行胶囊右侧已用时格式（纯函数）：负数按 0，进位与补零稳定。 */
    @Test
    public void formatElapsed_mmss() {
        assertEquals("0:00", RunningIndicator.formatElapsed(-500));
        assertEquals("0:00", RunningIndicator.formatElapsed(0));
        assertEquals("0:09", RunningIndicator.formatElapsed(9999));
        assertEquals("1:05", RunningIndicator.formatElapsed(65000));
        assertEquals("61:01", RunningIndicator.formatElapsed(3661000));
    }
}
