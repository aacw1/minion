package com.minion.core.llm;

public class LlmException extends Exception {

    /** MALFORMED_RESPONSE：SSE 帧连续畸形（网关插帧/半截 JSON），按可重试的响应数据异常处理 */
    public enum Type { AUTH, RATE_LIMIT, BAD_REQUEST, NETWORK, TIMEOUT, OTHER, EMPTY_RESPONSE, MALFORMED_RESPONSE, SERVER_ERROR }

    public final Type type;
    public final boolean retryable;
    /** HTTP 状态码（非 HTTP 错误为 0；瞬时错误长重试判断依据） */
    public final int httpCode;
    /** 原始响应体（HTTP 错误为响应体；SERVER_ERROR 为触发异常的 SSE data JSON 原文；其余未捕获为 null） */
    public final String body;

    public LlmException(Type type, String message, boolean retryable) {
        this(type, message, retryable, 0, null);
    }

    public LlmException(Type type, String message, boolean retryable, int httpCode, String body) {
        super(message);
        this.type = type;
        this.retryable = retryable;
        this.httpCode = httpCode;
        this.body = body;
    }

    public static LlmException of(int httpCode, String body) {
        if (httpCode == 401 || httpCode == 403) {
            return new LlmException(Type.AUTH, "认证失败(" + httpCode + ")，请检查 config.properties 的 model.key", false, httpCode, body);
        }
        if (httpCode == 429) {
            return new LlmException(Type.RATE_LIMIT, "请求过于频繁(" + httpCode + ")，限流中，请稍后重试", true, httpCode, body);
        }
        if (httpCode == 400) {
            // 带 body：400 根因（如上下文超限、tool_call 配对）只在响应体里，
            // 曾只给通用文案导致无法诊断
            String detail = truncate(body);
            String msg = "请求被拒绝(400)";
            if (!detail.isEmpty()) msg += "：\n" + detail;
            return new LlmException(Type.BAD_REQUEST, msg, false, httpCode, body);
        }
        return new LlmException(Type.OTHER, "API 错误(" + httpCode + "): " + truncate(body), httpCode >= 500, httpCode, body);
    }

    /** 灵豆限额：HTTP 200 响应里的 SSE error 事件（`event: error` + 单行 `data:` JSON），
     *  code=RateLimitError 且 message 含「灵豆达到限额」。仅用于识别/文案，
     *  不参与异常分类与重试策略（429 等非 200 形态保持原样）。 */
    public static boolean isQuotaError(String code, String message) {
        return "RateLimitError".equalsIgnoreCase(code == null ? "" : code.trim())
                && message != null && message.contains("灵豆达到限额");
    }

    /** HTTP 200 SSE error 帧的可重试服务异常：仅看 error.message 是否字面包含约定四关键词之一。
     *  严格只匹配这四个词，不匹配 code/type/其它字段，不做空白归一化或扩词。 */
    public static boolean isRetryableServerMessage(String message) {
        if (message == null) return false;
        return message.contains("服务内部异常")
                || message.contains("连接API网关错误")
                || message.contains("模型服务拥挤")
                || message.contains("模型预测发生异常");
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
