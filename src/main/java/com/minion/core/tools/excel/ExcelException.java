package com.minion.core.tools.excel;

/** Excel 工具的用户可读错误：由工具层捕获并转成 ToolResult.error，不把堆栈暴露给模型。 */
public class ExcelException extends Exception {
    public ExcelException(String message) { super(message); }
}
