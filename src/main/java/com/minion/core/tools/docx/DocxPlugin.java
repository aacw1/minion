package com.minion.core.tools.docx;

import com.minion.core.tools.Tool;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Word 可插拔工具插件：读取 / 生成 / 修改本地 .docx 文件。
 * 无需额外配置，启用开关即「工具描述是否注入」的开关（由 ToolRegistry gate 统一过滤）。
 * 设置页顺序由 ToolPluginManager 装配顺序决定（本插件固定第二位，excel 之后）。
 */
public class DocxPlugin implements ToolPlugin {

    private final DocxConfig config;
    private final Runnable saver;

    public DocxPlugin(DocxConfig config, Runnable saver) {
        this.config = config == null ? new DocxConfig() : config;
        this.saver = saver;
    }

    @Override public String id() { return "docx"; }

    @Override public String displayName() { return "Word"; }

    @Override public String statusText() { return "读取/生成/修改 .docx 文档"; }

    /** 无连接/数据源等前置配置，恒可启用 */
    @Override public boolean canEnable() { return true; }

    @Override public boolean enabled() { return config.enabled; }

    @Override
    public void setEnabled(boolean on) {
        config.enabled = on;
        save();
    }

    @Override
    public List<Tool> createTools(ToolContext ctx) {
        List<Tool> list = new ArrayList<Tool>();
        list.add(new DocxReadTool(ctx));
        list.add(new DocxWriteTool(ctx));
        list.add(new DocxEditTool(ctx));
        return Collections.unmodifiableList(list);
    }

    public DocxConfig config() { return config; }

    private void save() {
        if (saver != null) saver.run();
    }
}
