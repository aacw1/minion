package com.minion.core.tools.docx;

import com.minion.core.tools.Tool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/** docx 插件：默认关闭、可启用、落盘、三个工具装配 */
public class DocxPluginTest {

    private Path dir() throws Exception {
        Path d = Files.createTempDirectory("docx-plugin-test");
        d.toFile().deleteOnExit();
        return d;
    }

    @Test
    public void pluginIdentityAndEnablePersistence() throws Exception {
        Path d = dir();
        ToolStore store = ToolStore.load(d);
        DocxPlugin p = new DocxPlugin(store.docxConfig(), new Runnable() {
            @Override public void run() { store.save(); }
        });
        assertEquals("docx", p.id());
        assertEquals("Word", p.displayName());
        assertTrue(p.statusText().contains("docx"));
        assertTrue("无前置配置，恒可启用", p.canEnable());
        assertFalse("默认关闭", p.enabled());

        p.setEnabled(true);
        assertTrue(p.enabled());
        ToolStore reloaded = ToolStore.load(d);
        assertTrue("启用状态落盘", reloaded.docxConfig().enabled);
    }

    @Test
    public void createToolsProducesReadWriteEdit() throws Exception {
        DocxPlugin p = new DocxPlugin(new DocxConfig(), null);
        ToolContext ctx = new ToolContext(new Workspace(dir().toString()), null, null, null);
        List<Tool> tools = p.createTools(ctx);
        assertEquals(3, tools.size());
        assertEquals("DocxRead", tools.get(0).name());
        assertEquals("DocxWrite", tools.get(1).name());
        assertEquals("DocxEdit", tools.get(2).name());
        assertTrue("启用后描述可注入", tools.get(0).description().contains(".docx"));
    }
}
