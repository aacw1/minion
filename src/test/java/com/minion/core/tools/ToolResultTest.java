package com.minion.core.tools;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ToolResultTest {

    @Test
    public void preview_multiLineShowsFirstLineAndCount() {
        ToolResult r = ToolResult.success("line1\nline2\nline3");
        assertEquals("line1\n(3 lines)", r.preview());
        ToolResult single = ToolResult.success("only one");
        assertEquals("only one", single.preview());
    }

    /** 空输出占位固定启用：空输出→占位；非空→原样；null 安全 */
    @Test
    public void outputForApi_placeholderRules() {
        assertEquals("输出内容为空", ToolResult.outputForApi(""));
        assertEquals("输出内容为空", ToolResult.outputForApi("   \n "));
        assertEquals("输出内容为空", ToolResult.outputForApi(null));
        assertEquals("mvn success", ToolResult.outputForApi("mvn success"));
    }
}
