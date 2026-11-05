package com.minion.core.llm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.google.gson.stream.JsonReader;

import java.io.StringReader;

/**
 * 模型输出的工具参数（tool_calls.arguments）宽松解析。
 *
 * 线上实证（提问工具高频）：模型偶发在**完整 JSON 值之后**再吐尾随杂讯 —— 多余的右花括号、
 * 中文标点（。，）、markdown 反引号、第二个 JSON 等。JsonParser.parseString 读完第一个值后，
 * 会用一个**非 lenient** 的 reader 再检查「文档是否消费完」，遇到杂讯即抛
 * MalformedJsonException: Use JsonReader.setLenient(true) to accept malformed JSON ...
 * 整段参数被弃用、工具直接失败（错误文案还会误导排查方向）。
 *
 * 本类改为手动 JsonReader：开 lenient（容忍未转义换行/单引号/裸键等模型常见写法），
 * 且只读**第一个完整 JSON 值**、不检查尾部 —— 尾部杂讯丢弃，值内部的真畸形照旧抛异常
 * （交调用方报错给模型重发）。尾部杂讯一律无害：工具参数只需第一个对象的语义。
 */
public final class ToolArguments {

    private ToolArguments() { }

    /**
     * 解析工具参数文本。
     *
     * @param arguments arguments 原文（null/空白视为空对象）
     * @return 参数对象（永不为 null）
     * @throws JsonSyntaxException 值本身无法解析（截断、非法转义等）或不是 JSON 对象
     */
    public static JsonObject parse(String arguments) {
        if (arguments == null || arguments.trim().isEmpty()) return new JsonObject();
        try {
            return parseOnce(arguments);
        } catch (JsonParseException e) {
            // 窄兜底：只救「模型把参数多包一层 arguments 且漏闭合」这一种线上实证形态
            // （2026-11-05 三次会话：{"arguments": {…} 少结尾 }，报 Unterminated object path $.arguments）。
            // 其它键的截断不补全——保持「畸形交模型重发」的原语义。
            JsonObject repaired = repairNestedArguments(arguments);
            if (repaired != null) return repaired;
            throw e;
        }
    }

    /** 单次宽松解析：lenient + 只读第一个完整值（尾部杂讯不参与检查） */
    private static JsonObject parseOnce(String arguments) {
        JsonReader reader = new JsonReader(new StringReader(arguments));
        reader.setLenient(true);
        JsonElement e = JsonParser.parseReader(reader); // 只读第一个完整值，尾部杂讯不参与检查
        if (e == null || e.isJsonNull()) return new JsonObject();
        if (!e.isJsonObject()) {
            throw new JsonSyntaxException("工具参数不是 JSON 对象: " + brief(e));
        }
        return e.getAsJsonObject();
    }

    /**
     * 修补 {@code {"arguments": {…}}} 包装的残缺参数：首键必须是 arguments，
     * 补齐尾部未闭合的字符串与括号后重新解析；任一条件不满足返回 null（调用方抛原异常）。
     */
    private static JsonObject repairNestedArguments(String raw) {
        String s = raw.trim();
        if (!s.startsWith("{")) return null;
        if (!"arguments".equals(firstKey(s))) return null;
        String closed = closeUnterminated(s);
        if (closed == null) return null;
        try {
            JsonObject o = parseOnce(closed);
            return o.has("arguments") ? o : null;
        } catch (RuntimeException e) {
            return null; // 补全后仍畸形：不吞错，交调用方报错
        }
    }

    /** 首个键名（跳过 '{' 与空白；支持引号/裸键）：取不到返回 null */
    private static String firstKey(String s) {
        int i = 1;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        if (i >= s.length()) return null;
        char c = s.charAt(i);
        if (c == '"' || c == '\'') {
            StringBuilder sb = new StringBuilder();
            for (i++; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '\\' && i + 1 < s.length()) {
                    sb.append(s.charAt(++i));
                    continue;
                }
                if (ch == c) break;
                sb.append(ch);
            }
            return sb.toString().trim();
        }
        int start = i;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '_' && ch != '-') break;
            i++;
        }
        return i > start ? s.substring(start, i) : null;
    }

    /**
     * 补齐尾部未闭合的字符串与括号（只补，不改内容）；无需补全或转义悬挂时返回 null。
     * 引号内（含转义）的括号不参与计数，避免把字符串里的 { } [ ] 当结构。
     */
    static String closeUnterminated(String s) {
        StringBuilder stack = new StringBuilder(); // 未闭合的 { / [
        boolean inString = false;
        boolean escape = false;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escape) escape = false;
                else if (c == '\\') escape = true;
                else if (c == quote) inString = false;
                continue;
            }
            if (c == '"' || c == '\'') {
                inString = true;
                quote = c;
            } else if (c == '{' || c == '[') {
                stack.append(c);
            } else if (c == '}' || c == ']') {
                if (stack.length() == 0) return null; // 多余的右括号：结构已乱，不猜
                stack.setLength(stack.length() - 1);
            }
        }
        if (escape) return null; // 悬挂转义：补引号语义不明，放弃
        if (!inString && stack.length() == 0) return null; // 本来就完整：不是本兜底的活
        StringBuilder out = new StringBuilder(s);
        if (inString) out.append(quote);
        for (int i = stack.length() - 1; i >= 0; i--) {
            out.append(stack.charAt(i) == '{' ? '}' : ']');
        }
        return out.toString();
    }

    /** 非对象参数的展示截断（防超长数组/字符串撑爆错误消息） */
    private static String brief(JsonElement e) {
        String s = e.toString();
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }
}
