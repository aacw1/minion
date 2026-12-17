package com.minion.gui.chat;

import org.junit.Test;

import static org.junit.Assert.*;

/** ChatView 工具调用/结果渲染纯函数测试（无 JavaFX 依赖） */
public class ChatViewToolBodyTest {

    // ---- toolCallBody ----

    @Test
    public void toolCallBody_edit_producesDiff() {
        String args = "{\"path\":\"a.java\",\"oldString\":\"旧行1\\n旧行2\\n旧行3\","
                + "\"newString\":\"旧行1\\n新行2\\n旧行3\"}";
        String body = ChatView.toolCallBody("Edit", args);
        assertEquals("- 旧行2\n+ 新行2", body);
    }

    @Test
    public void toolCallBody_write_producesDiff() {
        String args = "{\"path\":\"b.txt\",\"oldString\":\"\",\"newString\":\"第一行\\n第二行\"}";
        String body = ChatView.toolCallBody("Write", args);
        assertEquals("+ 第一行\n+ 第二行", body);
    }

    @Test
    public void toolCallBody_otherTool_fullJson() {
        String args = "{\"command\":\"git status\",\"timeoutSeconds\":30}";
        assertEquals(args, ChatView.toolCallBody("Bash", args));
    }

    @Test
    public void toolCallBody_edit_malformedJson_fallbackToRaw() {
        assertEquals("not-json", ChatView.toolCallBody("Edit", "not-json"));
    }

    @Test
    public void toolCallBody_nullData_emptyJson() {
        assertEquals("{}", ChatView.toolCallBody("Bash", null));
    }

    @Test
    public void toolCallBody_edit_noChanges_returnsRawJson() {
        String args = "{\"path\":\"a.java\",\"oldString\":\"x\",\"newString\":\"x\"}";
        assertEquals(args, ChatView.toolCallBody("Edit", args));
    }

    // ---- toolCallSummary ----

    @Test
    public void toolCallSummary_edit_includesPath() {
        assertEquals("Edit → src/foo.java",
                ChatView.toolCallSummary("Edit", "{\"path\":\"src/foo.java\"}"));
    }

    @Test
    public void toolCallSummary_otherTool_nameOnly() {
        assertEquals("Bash", ChatView.toolCallSummary("Bash", "{\"command\":\"ls\"}"));
    }

    // ---- toolResultBody ----

    @Test
    public void toolResultBody_success_returnsOutput() {
        assertEquals("line1\nline2", ChatView.toolResultBody("ok\nline1\nline2"));
    }

    @Test
    public void toolResultBody_error_returnsReason() {
        assertEquals("第一行\n第二行", ChatView.toolResultBody("error:第一行\n第二行"));
    }

    @Test
    public void toolResultBody_legacyOk_noOutput() {
        assertEquals("", ChatView.toolResultBody("ok"));
        assertEquals("", ChatView.toolResultBody(null));
    }

    // ---- toolResultBody(name, data)：AskUserQuestion 回答去重 ----
    // 回答已由 SessionController.onAskUserDone 投递 USER_SUPPLEMENT（【输入】段）渲染，
    // TOOL_RESULT 再渲染一遍 → 同一段文本在消息区出现两次

    @Test
    public void toolResultBody_askUserQuestion_suppressed() {
        assertEquals("回答已由【输入】段渲染，不得重复",
                "", ChatView.toolResultBody("AskUserQuestion", "ok\n方案B"));
        assertEquals("", ChatView.toolResultBody("AskUserQuestion", "ok"));
    }

    /** 去重只针对成功态：失败原因（如空参数快速失败）没有任何其他渲染路径，吞掉即用户与模型都看不到 */
    @Test
    public void toolResultBody_askUserQuestion_failureStillShown() {
        assertEquals("AskUserQuestion 缺少问题内容",
                ChatView.toolResultBody("AskUserQuestion", "error:AskUserQuestion 缺少问题内容"));
    }

    @Test
    public void toolResultBody_otherTool_unchanged() {
        assertEquals("line1", ChatView.toolResultBody("Read", "ok\nline1"));
        assertEquals("坏了", ChatView.toolResultBody("AskUserQuestionLike", "error:坏了"));
    }

    // ---- defaultExpanded（折叠语义：长内容默认折叠、短内容默认展开）----

    @Test
    public void defaultExpanded_longText_false() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CollapsibleText.COLLAPSE_THRESHOLD + 100; i++) sb.append('x');
        assertFalse("长内容应默认折叠", ChatView.defaultExpanded(sb.toString()));
    }

    @Test
    public void defaultExpanded_shortText_true() {
        assertTrue("短内容应默认展开", ChatView.defaultExpanded("短内容"));
    }

    @Test
    public void defaultExpanded_nullOrEmpty_true() {
        assertTrue(ChatView.defaultExpanded(null));
        assertTrue(ChatView.defaultExpanded(""));
    }

    // ---- v3：答案优先（工具/失败默认折叠）----

    @Test
    public void initiallyExpanded_toolAlwaysCollapsedUnlessForced() {
        assertFalse("短工具调用也不自动展开",
                ChatView.initiallyExpanded("log-tool", ChatView.StreamKind.NONE, false, "{\"path\":\"a\"}"));
        assertFalse("失败工具结果默认折叠成红色摘要",
                ChatView.initiallyExpanded("log-error", ChatView.StreamKind.NONE, false, "编译失败"));
        assertTrue("AskUserQuestion 强制展开不受影响",
                ChatView.initiallyExpanded("log-tool", ChatView.StreamKind.NONE, true, "选哪个？"));
    }

    @Test
    public void initiallyExpanded_otherCollapsibleKeepsLengthRule() {
        assertTrue(ChatView.initiallyExpanded("log-subagent", ChatView.StreamKind.NONE, false, "短报告"));
        assertTrue("思考流式先展开", ChatView.initiallyExpanded("log-think", ChatView.StreamKind.THINK, false, "短"));
    }

    // ---- v3：工具参数摘要（与工具名分列）----

    @Test
    public void toolArgSummary_extractsPrimaryArgument() {
        assertEquals("src/Foo.java", ChatView.toolArgSummary("Read", "{\"path\":\"src/Foo.java\",\"offset\":1}"));
        assertEquals("git status", ChatView.toolArgSummary("Bash", "{\"command\":\"git status\"}"));
        assertEquals("TODO", ChatView.toolArgSummary("Grep", "{\"pattern\":\"TODO\",\"path\":\"src\"}"));
    }

    @Test
    public void toolArgSummary_unknownOrMalformed_fallsBackToSingleLine() {
        assertEquals("", ChatView.toolArgSummary("Tool", "{\"foo\":1}"));
        assertEquals("not json", ChatView.toolArgSummary("Tool", "not   json"));
        assertEquals("", ChatView.toolArgSummary("Tool", "{}"));
    }

    // ---- v3：工具耗时展示 ----

    @Test
    public void formatDurationMs_ranges() {
        assertEquals("0ms", ChatView.formatDurationMs(-1));
        assertEquals("86ms", ChatView.formatDurationMs(86));
        assertEquals("1.2s", ChatView.formatDurationMs(1234));
        assertEquals("1m 5s", ChatView.formatDurationMs(65000));
    }
}
