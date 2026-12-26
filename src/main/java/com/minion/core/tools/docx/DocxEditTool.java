package com.minion.core.tools.docx;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 就地修改已有 .docx：文本查找替换、按 1-based 表格行列改单元格、追加 Markdown。
 * 未修改的内容由 XWPF 保留；保存走同目录临时文件 + 原子替换。
 * 修改现有文件恒为高危操作（覆盖确认由 ConfirmGate 统一处理）。
 */
public class DocxEditTool extends DocxTool {

    public static final int MAX_FIND_CHARS = 1000;
    public static final int MAX_REPLACE_CHARS = 10000;

    public DocxEditTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "DocxEdit"; }

    @Override
    public String description() {
        return "修改已有 Word 文档（.docx）并就地保存。path 为文件；"
                + "replace 数组 [{find, replace, all, matchCase}] 做文本查找替换"
                + "（find 必填；replace 可为空串表示删除；all 默认 true；matchCase 默认 true；"
                + "支持正文段落与表格单元格，跨 run 匹配尽量保留格式）；"
                + "tableCells 数组 [{table, row, col, text}] 按 1-based 表格/行/列改单元格"
                + "（只支持正文顶层表格；text 可为空串清空）；"
                + "appendMarkdown 把一段 Markdown 追加到文末（语法同 DocxWrite）。"
                + "至少提供一项操作。修改已有文件可能需确认；只支持 .docx，不支持 .doc/.docm。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "修改已有 .docx 并保存");
        JsonObject props = new JsonObject();
        props.add("path", stringProp("必填：已存在的 .docx 路径（相对路径以会话当前目录为基准，也可用绝对路径）"));
        props.add("replace", replaceSchema());
        props.add("tableCells", tableCellsSchema());
        props.add("appendMarkdown", stringProp("追加到文末的 Markdown（可选；语法同 DocxWrite）"));
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);
        return schema;
    }

    private static JsonObject replaceSchema() {
        JsonObject arr = new JsonObject();
        arr.addProperty("type", "array");
        arr.addProperty("description", "文本替换列表；每项 {find, replace, all, matchCase}");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject p = new JsonObject();
        p.add("find", stringProp("要查找的文本（必填，最长 " + MAX_FIND_CHARS + " 字符）"));
        p.add("replace", stringProp("替换文本；空串表示删除；最长 " + MAX_REPLACE_CHARS + " 字符"));
        p.add("all", boolProp("是否替换所有匹配，默认 true；false 时每个段落只替换第一个"));
        p.add("matchCase", boolProp("是否区分大小写，默认 true"));
        item.add("properties", p);
        JsonArray req = new JsonArray();
        req.add("find");
        item.add("required", req);
        arr.add("items", item);
        return arr;
    }

    private static JsonObject tableCellsSchema() {
        JsonObject arr = new JsonObject();
        arr.addProperty("type", "array");
        arr.addProperty("description", "表格单元格更新列表；1-based 表格/行/列");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject p = new JsonObject();
        p.add("table", intProp("第几个表格（1-based；DocxRead 输出中的“表 N”）"));
        p.add("row", intProp("第几行（1-based）"));
        p.add("col", intProp("第几列（1-based）"));
        p.add("text", stringProp("新文本；空串清空；换行会写成段内换行"));
        item.add("properties", p);
        JsonArray req = new JsonArray();
        req.add("table");
        req.add("row");
        req.add("col");
        req.add("text");
        item.add("required", req);
        arr.add("items", item);
        return arr;
    }

    @Override public boolean isHighRisk(JsonObject args) { return true; }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) {
            return ToolResult.error("缺少 path 参数（字符串）");
        }
        String rawPath = args.get("path").getAsString();
        Path path = resolvePath(rawPath);
        if (path == null) {
            return workspace() == null ? missingContext() : ToolResult.error("非法路径: " + rawPath);
        }
        if (!Files.exists(path)) return ToolResult.error("文件不存在: " + path);
        if (Files.isDirectory(path)) return ToolResult.error("是目录，不是 Word 文件: " + path);
        try {
            DocxSupport.checkEditableExtension(path);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }
        ToolResult guard = guardWrite(args, path);
        if (guard != null) return guard;

        JsonArray replace = null;
        JsonArray tableCells = null;
        String appendMarkdown = null;
        try {
            replace = optArray(args, "replace");
            tableCells = optArray(args, "tableCells");
            if (args.has("appendMarkdown") && !args.get("appendMarkdown").isJsonNull()) {
                if (!args.get("appendMarkdown").isJsonPrimitive()) {
                    return ToolResult.error("appendMarkdown 必须是字符串");
                }
                appendMarkdown = args.get("appendMarkdown").getAsString();
                if (appendMarkdown.length() > DocxSupport.MAX_MARKDOWN_CHARS) {
                    return ToolResult.error("appendMarkdown 过长（" + appendMarkdown.length()
                            + " 字符，上限 " + DocxSupport.MAX_MARKDOWN_CHARS + " 字符）");
                }
            }
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }

        boolean hasOperation = (replace != null && replace.size() > 0)
                || (tableCells != null && tableCells.size() > 0)
                || (appendMarkdown != null && !appendMarkdown.trim().isEmpty());
        if (!hasOperation) {
            return ToolResult.error("没有可执行的修改：请提供 replace、tableCells 或 appendMarkdown");
        }
        if (replace != null && replace.size() > DocxSupport.MAX_REPLACE_OPERATIONS) {
            return ToolResult.error("replace 条数超过上限 " + DocxSupport.MAX_REPLACE_OPERATIONS);
        }

        ReentrantLock[] lockHolder = new ReentrantLock[1];
        ToolResult lockError = acquirePathLock(path, lockHolder);
        if (lockError != null) return lockError;

        XWPFDocument doc = null;
        try {
            doc = DocxSupport.open(path, true);
            int replaced = 0;
            int cells = 0;
            boolean appended = false;

            if (replace != null) {
                for (int i = 0; i < replace.size(); i++) {
                    if (!replace.get(i).isJsonObject()) {
                        return ToolResult.error("replace[" + i + "] 必须是对象");
                    }
                    JsonObject spec = replace.get(i).getAsJsonObject();
                    String find = DocxSupport.sanitizeText(
                            requiredString(spec, "find", i, "replace"));
                    String replacement = DocxSupport.sanitizeText(
                            optionalString(spec, "replace", ""));
                    if (find.isEmpty()) {
                        return ToolResult.error("replace[" + i + "].find 不能为空");
                    }
                    if (find.length() > MAX_FIND_CHARS) {
                        return ToolResult.error("replace[" + i + "].find 超过 " + MAX_FIND_CHARS + " 字符");
                    }
                    if (replacement.length() > MAX_REPLACE_CHARS) {
                        return ToolResult.error("replace[" + i + "].replace 超过 "
                                + MAX_REPLACE_CHARS + " 字符");
                    }
                    boolean all = boolArg(spec, "all", true);
                    boolean matchCase = boolArg(spec, "matchCase", true);
                    int n = DocxTextReplace.replace(doc, find, replacement, all, matchCase,
                            DocxSupport.MAX_REPLACE_HITS - replaced);
                    replaced += n;
                    if (replaced > DocxSupport.MAX_REPLACE_HITS) {
                        return ToolResult.error("替换命中超过上限 " + DocxSupport.MAX_REPLACE_HITS
                                + " 处，请缩小查找范围");
                    }
                }
            }

            if (tableCells != null) {
                for (int i = 0; i < tableCells.size(); i++) {
                    if (!tableCells.get(i).isJsonObject()) {
                        return ToolResult.error("tableCells[" + i + "] 必须是对象");
                    }
                    ToolResult err = applyTableCell(doc, tableCells.get(i).getAsJsonObject(), i);
                    if (err != null) return err;
                    cells++;
                }
            }

            if (appendMarkdown != null && !appendMarkdown.trim().isEmpty()) {
                appendBlankIfNeeded(doc);
                new DocxMarkdownWriter(doc, DocxWriteOptions.defaults()).render(appendMarkdown);
                appended = true;
            }

            if (replaced == 0 && cells == 0 && !appended) {
                return ToolResult.error("没有找到要替换的文本，也未修改表格/追加内容");
            }

            DocxSupport.save(doc, path);
            StringBuilder msg = new StringBuilder("已修改 ").append(path.toAbsolutePath()).append("（");
            if (replaced > 0) msg.append("替换 ").append(replaced).append(" 处");
            if (cells > 0) {
                if (replaced > 0) msg.append("，");
                msg.append("更新 ").append(cells).append(" 个表格单元格");
            }
            if (appended) {
                if (replaced > 0 || cells > 0) msg.append("，");
                msg.append("追加 Markdown");
            }
            msg.append("）");
            return ToolResult.success(msg.toString());
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("修改 Word 失败: " + DocxSupport.firstLine(e.getMessage()));
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Exception ignored) { }
            }
            releasePathLock(lockHolder);
        }
    }

    /** 返回 null 表示成功；否则返回错误结果 */
    private static ToolResult applyTableCell(XWPFDocument doc, JsonObject spec, int index)
            throws DocxException {
        int tableNo = intValue(spec, "table", index, "tableCells");
        int rowNo = intValue(spec, "row", index, "tableCells");
        int colNo = intValue(spec, "col", index, "tableCells");
        if (!spec.has("text") || spec.get("text").isJsonNull()) {
            return ToolResult.error("tableCells[" + index + "].text 必须显式给出（清空请传空串）");
        }
        if (!spec.get("text").isJsonPrimitive()) {
            return ToolResult.error("tableCells[" + index + "].text 必须是字符串");
        }
        String text = spec.get("text").getAsString();
        if (text.length() > DocxSupport.MAX_CELL_TEXT) {
            return ToolResult.error("tableCells[" + index + "].text 超过 "
                    + DocxSupport.MAX_CELL_TEXT + " 字符");
        }
        List<XWPFTable> tables = doc.getTables();
        if (tableNo < 1 || tableNo > tables.size()) {
            return ToolResult.error("tableCells[" + index + "].table 越界：共有 "
                    + tables.size() + " 个表格（1-based）");
        }
        XWPFTable table = tables.get(tableNo - 1);
        if (rowNo < 1 || rowNo > table.getNumberOfRows()) {
            return ToolResult.error("tableCells[" + index + "].row 越界：表 " + tableNo
                    + " 共有 " + table.getNumberOfRows() + " 行（1-based）");
        }
        XWPFTableRow row = table.getRow(rowNo - 1);
        List<XWPFTableCell> cells = row.getTableCells();
        if (colNo < 1 || colNo > cells.size()) {
            return ToolResult.error("tableCells[" + index + "].col 越界：表 " + tableNo
                    + " 第 " + rowNo + " 行共有 " + cells.size() + " 列（1-based）");
        }
        setCellText(cells.get(colNo - 1), text);
        return null;
    }

    private static void setCellText(XWPFTableCell cell, String text) {
        List<XWPFParagraph> paragraphs = cell.getParagraphs();
        XWPFParagraph p;
        if (paragraphs.isEmpty()) {
            p = cell.addParagraph();
        } else {
            p = paragraphs.get(0);
            for (int i = paragraphs.size() - 1; i >= 1; i--) cell.removeParagraph(i);
        }
        for (int i = p.getRuns().size() - 1; i >= 0; i--) p.removeRun(i);
        p.setSpacingBefore(0);
        p.setSpacingAfter(0);
        p.setSpacingBetween(1.15);
        p.setAlignment(ParagraphAlignment.LEFT);
        writePlainText(p, text);
    }

    private static void writePlainText(XWPFParagraph p, String text) {
        String s = DocxSupport.sanitizeText(text);
        int start = 0;
        for (int i = 0; i <= s.length(); i++) {
            if (i == s.length() || s.charAt(i) == '\n' || s.charAt(i) == '\t') {
                if (i > start) addRun(p, s.substring(start, i));
                if (i < s.length()) {
                    XWPFRun r = p.createRun();
                    styleRun(r);
                    if (s.charAt(i) == '\n') r.addBreak();
                    else r.addTab();
                }
                start = i + 1;
            }
        }
        if (p.getRuns().isEmpty()) p.createRun();
    }

    private static void addRun(XWPFParagraph p, String text) {
        for (int off = 0; off < text.length(); off += DocxSupport.MAX_RUN_TEXT) {
            int end = Math.min(text.length(), off + DocxSupport.MAX_RUN_TEXT);
            XWPFRun r = p.createRun();
            styleRun(r);
            r.setText(text.substring(off, end));
        }
    }

    private static void styleRun(XWPFRun r) {
        r.setFontSize(11);
        r.setFontFamily("Times New Roman", XWPFRun.FontCharRange.ascii);
        r.setFontFamily("Times New Roman", XWPFRun.FontCharRange.hAnsi);
        r.setFontFamily("宋体", XWPFRun.FontCharRange.eastAsia);
    }

    private static void appendBlankIfNeeded(XWPFDocument doc) {
        List<IBodyElement> elements = doc.getBodyElements();
        if (elements.isEmpty()) return;
        IBodyElement last = elements.get(elements.size() - 1);
        if (last instanceof XWPFParagraph) {
            XWPFParagraph p = (XWPFParagraph) last;
            if (p.getText() != null && !p.getText().trim().isEmpty()) doc.createParagraph();
        } else {
            doc.createParagraph();
        }
    }

    private static String requiredString(JsonObject o, String key, int index, String array)
            throws DocxException {
        if (!o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) {
            throw new DocxException(array + "[" + index + "]." + key + " 必须是字符串");
        }
        return o.get(key).getAsString();
    }

    private static String optionalString(JsonObject o, String key, String def) {
        if (!o.has(key) || o.get(key).isJsonNull()) return def;
        try {
            return o.get(key).getAsString();
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static JsonArray optArray(JsonObject args, String key) throws DocxException {
        if (!args.has(key) || args.get(key).isJsonNull()) return null;
        if (!args.get(key).isJsonArray()) throw new DocxException(key + " 必须是数组");
        return args.getAsJsonArray(key);
    }

    private static int intValue(JsonObject o, String key, int index, String array)
            throws DocxException {
        if (!o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) {
            throw new DocxException(array + "[" + index + "]." + key + " 必须是整数");
        }
        try {
            return o.get(key).getAsInt();
        } catch (RuntimeException e) {
            throw new DocxException(array + "[" + index + "]." + key + " 必须是整数");
        }
    }

    private static boolean boolArg(JsonObject o, String key, boolean def) {
        if (!o.has(key) || o.get(key).isJsonNull()) return def;
        try {
            JsonElement e = o.get(key);
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
            return Boolean.parseBoolean(e.getAsString().trim());
        } catch (RuntimeException ignored) {
            return def;
        }
    }

    private static JsonObject stringProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "string");
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject boolProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "boolean");
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject intProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "integer");
        p.addProperty("description", desc);
        return p;
    }
}
