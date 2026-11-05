package com.minion.core.tools.docx;

/** Word 工具内部可读异常（参数/格式/IO）；由工具捕获后转 ToolResult.error，不向模型抛堆栈。 */
public class DocxException extends Exception {

    public DocxException(String message) {
        super(message);
    }

    public DocxException(String message, Throwable cause) {
        super(message, cause);
    }
}
