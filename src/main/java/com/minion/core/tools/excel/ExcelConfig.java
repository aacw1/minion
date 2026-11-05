package com.minion.core.tools.excel;

/**
 * Excel 插件配置（tools.json 的 excel 段）：启用开关。
 * 与 mysql/ssh 不同，Excel 工具不需要连接/数据源等前置配置，默认关闭、可随时启用。
 */
public class ExcelConfig {
    public boolean enabled = false;
}
