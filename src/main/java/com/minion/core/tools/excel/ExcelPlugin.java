package com.minion.core.tools.excel;

import com.minion.core.tools.Tool;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Excel 可插拔工具插件：读取 / 写入 / 修改本地 Excel 文件。
 * 无需额外配置，启用开关即「工具描述是否注入」的开关（由 ToolRegistry gate 统一过滤）。
 * 设置页顺序由 ToolPluginManager 装配顺序决定（本插件固定第一位）。
 */
public class ExcelPlugin implements ToolPlugin {

    private final ExcelConfig config;
    private final Runnable saver;

    public ExcelPlugin(ExcelConfig config, Runnable saver) {
        this.config = config == null ? new ExcelConfig() : config;
        this.saver = saver;
    }

    @Override public String id() { return "excel"; }

    @Override public String displayName() { return "Excel"; }

    @Override public String statusText() { return "读取 .xlsx/.xls/.xlsm，写入 .xlsx"; }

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
        list.add(new ExcelReadTool(ctx));
        list.add(new ExcelWriteTool(ctx));
        list.add(new ExcelEditTool(ctx));
        return Collections.unmodifiableList(list);
    }

    public ExcelConfig config() { return config; }

    private void save() {
        if (saver != null) saver.run();
    }
}
