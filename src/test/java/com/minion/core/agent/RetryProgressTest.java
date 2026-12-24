package com.minion.core.agent;

import com.minion.core.llm.LlmException;
import org.junit.Test;

import static org.junit.Assert.*;

/** RetryProgress 值对象：重试进度链路传参（attempt=0 表示退出重试态） */
public class RetryProgressTest {

    /** 网络超时：无 HTTP 码，标签走 label */
    @Test
    public void from_timeout_mapsToNetworkLabel() {
        RetryProgress p = RetryProgress.from(3,
                new LlmException(LlmException.Type.TIMEOUT, "请求超时：60 秒内未收到模型输出", true));
        assertEquals(3, p.attempt);
        assertEquals("网络超时", p.label);
        assertEquals(0, p.httpCode);
        assertEquals("请求超时：60 秒内未收到模型输出", p.body);
    }

    /** 网络错误：同上，标签为"网络错误" */
    @Test
    public void from_networkError_mapsToNetworkLabel() {
        RetryProgress p = RetryProgress.from(7,
                new LlmException(LlmException.Type.NETWORK, "网络错误: Failed to connect to api.xx", true));
        assertEquals("网络错误", p.label);
        assertEquals(0, p.httpCode);
    }

    /** HTTP 错误：label 为 null，httpCode/body 照旧（零回归） */
    @Test
    public void from_httpError_keepsCodeAndNullLabel() {
        RetryProgress p = RetryProgress.from(2, LlmException.of(500, "{\"error\":\"boom\"}"));
        assertNull(p.label);
        assertEquals(500, p.httpCode);
        assertEquals("{\"error\":\"boom\"}", p.body);
    }

    /** ofNetwork 工厂：httpCode 恒 0，detail 落 body */
    @Test
    public void ofNetwork_carriesLabelAndDetail() {
        RetryProgress p = RetryProgress.ofNetwork(1, "网络超时", "timeout");
        assertEquals(1, p.attempt);
        assertEquals("网络超时", p.label);
        assertEquals(0, p.httpCode);
        assertEquals("timeout", p.body);
    }

    /** 总结文案前缀标签：429/500 用码，网络类用中文（避免输出"0 重试了 N 次"） */
    @Test
    public void tag_labelsPerErrorType() {
        assertEquals("429", RetryProgress.tag(LlmException.of(429, null)));
        assertEquals("500", RetryProgress.tag(LlmException.of(500, "x")));
        assertEquals("网络超时", RetryProgress.tag(
                new LlmException(LlmException.Type.TIMEOUT, "t", true)));
        assertEquals("网络错误", RetryProgress.tag(
                new LlmException(LlmException.Type.NETWORK, "n", true)));
    }

    /** 连续畸形帧：中文标签 + tag 前缀（LONG 类瞬时错误） */
    @Test
    public void from_malformedResponse_mapsToLabel() {
        LlmException e = new LlmException(LlmException.Type.MALFORMED_RESPONSE,
                "响应数据异常（连续 5 个畸形 SSE 帧）", true);
        assertEquals("数据异常", RetryProgress.from(2, e).label);
        assertEquals("数据异常", RetryProgress.tag(e));
        assertEquals(0, RetryProgress.from(2, e).httpCode);
    }

    /** 空响应：中文标签 + tag 前缀（LONG 类瞬时错误） */
    @Test
    public void from_emptyResponse_mapsToLabel() {
        LlmException e = new LlmException(LlmException.Type.EMPTY_RESPONSE, "空响应（服务端未返回内容）", true);
        assertEquals("空响应", RetryProgress.from(2, e).label);
        assertEquals("空响应", RetryProgress.tag(e));
        assertEquals(0, RetryProgress.from(2, e).httpCode);
    }

    /** 服务异常（HTTP 200 SSE error.message 命中约定关键词）：标签「服务异常」，body 保留原始 error JSON 报文 */
    @Test
    public void from_serverError_mapsToLabelWithRawPayload() {
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"AI服务内部异常###500 INTERNAL_SERVER_ERROR\",\"type\":\"server_error\"}}";
        LlmException e = new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: AI服务内部异常###500 INTERNAL_SERVER_ERROR", true, 0, raw);
        RetryProgress p = RetryProgress.from(2, e, 30000);
        assertEquals("服务异常", p.label);
        assertEquals(0, p.httpCode);
        assertEquals(raw, p.body);
        assertEquals(30000, p.nextDelayMs);
        assertEquals("服务异常", RetryProgress.tag(e));
    }

    /** 服务异常无 body 时退回异常消息，仍保持「服务异常」标签 */
    @Test
    public void from_serverErrorWithoutBody_fallsBackToMessage() {
        LlmException e = new LlmException(LlmException.Type.SERVER_ERROR, "服务异常: 模型服务拥挤", true);
        assertEquals("服务异常: 模型服务拥挤", RetryProgress.from(1, e).body);
        assertEquals("服务异常", RetryProgress.from(1, e).label);
    }
}
