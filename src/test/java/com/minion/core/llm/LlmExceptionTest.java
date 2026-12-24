package com.minion.core.llm;

import org.junit.Test;

import static org.junit.Assert.*;

/** LlmException.of 状态码映射与 httpCode/body 字段（瞬时错误长重试的判断依据） */
public class LlmExceptionTest {

    @Test
    public void of_429_rateLimit_carriesCode() {
        LlmException e = LlmException.of(429, null);
        assertEquals(LlmException.Type.RATE_LIMIT, e.type);
        assertTrue(e.retryable);
        assertEquals(429, e.httpCode);
    }

    @Test
    public void of_500_serverError_carriesCodeAndBody() {
        LlmException e = LlmException.of(500, "{\"error\":\"internal\"}");
        assertEquals(LlmException.Type.OTHER, e.type);
        assertTrue(e.retryable);
        assertEquals(500, e.httpCode);
        assertEquals("{\"error\":\"internal\"}", e.body);
    }

    @Test
    public void of_502_gatewayError_carriesCodeAndBody() {
        LlmException e = LlmException.of(502, "{\"message\":\"bad gateway\"}");
        assertEquals(502, e.httpCode);
        assertEquals("{\"message\":\"bad gateway\"}", e.body);
    }

    @Test
    public void of_503_otherServerError_retryable() {
        LlmException e = LlmException.of(503, "unavailable");
        assertTrue(e.retryable);
        assertEquals(503, e.httpCode);
    }

    @Test
    public void of_400_badRequest_notRetryable() {
        LlmException e = LlmException.of(400, "bad");
        assertEquals(LlmException.Type.BAD_REQUEST, e.type);
        assertFalse(e.retryable);
        assertEquals(400, e.httpCode);
    }

    @Test
    public void of_404_other_notRetryable() {
        LlmException e = LlmException.of(404, null);
        assertFalse(e.retryable);
        assertEquals(404, e.httpCode);
    }

    /** 灵豆限额识别：code=RateLimitError 且 message 含「灵豆达到限额」；其余组合不识别 */
    @Test
    public void isQuotaError_requiresCodeAndMessageKeyword() {
        assertTrue(LlmException.isQuotaError("RateLimitError", "流量控制###灵豆达到限额，请稍后再试"));
        assertTrue(LlmException.isQuotaError("ratelimiterror", "灵豆达到限额"));
        assertFalse("code 不匹配", LlmException.isQuotaError("RateLimit", "灵豆达到限额"));
        assertFalse("message 不含关键词", LlmException.isQuotaError("RateLimitError", "请求过于频繁"));
        assertFalse(LlmException.isQuotaError(null, "灵豆达到限额"));
        assertFalse(LlmException.isQuotaError("RateLimitError", null));
    }

    /** 2026-12-22 约定三词 + 2026-12-24 新增「模型预测发生异常」：只认四词字面包含，不扩词、不忽略空格 */
    @Test
    public void isRetryableServerMessage_onlyExactFourKeywords() {
        assertTrue(LlmException.isRetryableServerMessage("AI服务内部异常###500 INTERNAL_SERVER_ERROR"));
        assertTrue(LlmException.isRetryableServerMessage("Failed: 连接API网关错误 (10.208.108.33:8021)"));
        assertTrue(LlmException.isRetryableServerMessage("当前模型服务拥挤，响应超时，请稍后再试!"));
        assertTrue("2026-12-24 新增关键词：message 是带转义引号的嵌套文本也可字面命中",
                LlmException.isRetryableServerMessage(
                        "(\"codeid\":\"3004080001\",\"Data_Enqr_Rslt\":\"模型预测发生异常!\")"));
        assertTrue(LlmException.isRetryableServerMessage("模型预测发生异常"));
        assertFalse("不扩词为『服务内部错误』", LlmException.isRetryableServerMessage("服务内部错误"));
        assertFalse("不做空格归一化", LlmException.isRetryableServerMessage("连接 API 网关错误"));
        assertFalse("单独的『响应超时』不算", LlmException.isRetryableServerMessage("响应超时，请稍后再试"));
        assertFalse("灵豆限额不算", LlmException.isRetryableServerMessage("流量控制###灵豆达到限额"));
        assertFalse("近义文案不算", LlmException.isRetryableServerMessage("模型服务超时"));
        assertFalse("缺字不算", LlmException.isRetryableServerMessage("当前服务拥挤，请稍后再试"));
        assertFalse("近义新词不算", LlmException.isRetryableServerMessage("模型预测异常"));
        assertFalse("只出现 codeid 不算", LlmException.isRetryableServerMessage("(\"codeid\":\"3004080001\")"));
        assertFalse(LlmException.isRetryableServerMessage(""));
        assertFalse(LlmException.isRetryableServerMessage(null));
    }
}
