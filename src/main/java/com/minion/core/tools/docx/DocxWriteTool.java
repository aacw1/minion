package com.minion.core.tools.docx;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 新建/覆盖 .docx：用 Markdown 生成正文，自动 A4/宋体/1.5 倍行距排版。
 * 覆盖已存在文件属高危操作；写入先落同目录临时文件再原子替换，失败不破坏原文件。
 */
public class DocxWriteTool extends DocxTool {

    public static final double MIN_FONT_SIZE = 9.0;
    public static final double MAX_FONT_SIZE = 16.0;
    public static final double MIN_LINE_SPACING = 1.0;
    public static final double MAX_LINE_SPACING = 3.0;

    public DocxWriteTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "DocxWrite"; }

    @Override
    public String description() {
        return "用 Markdown 新建或覆盖 Word 文档（.docx）。path 为目标文件；markdown 为正文；"
                + "title 可选（居中 22pt 标题）；fontSize 默认 11、lineSpacing 默认 1.5、"
                + "firstLineIndent 默认 true（正文首行缩进 2 字符）。"
                + "支持 # 标题、段落、**粗体**、*斜体*、~~删除线~~、`行内代码`、[链接](url)、"
                + "无序/有序列表（可嵌套）、GFM 表格、围栏代码块、> 引用、--- 分隔线、"
                + "单独一行 <!-- pagebreak --> 分页；图片以 [图片：alt] 占位。"
                + "自动排版 A4、宋体/Times New Roman、两端对齐、1.5 倍行距；表格带边框和表头底色。"
                + "只支持 .docx（不写 .doc/.docm）；覆盖已有文件可能需确认。"
                + "生成后可直接用 DocxRead 回读。上限：" + DocxSupport.MAX_MARKDOWN_CHARS
                + " 字符、" + DocxSupport.MAX_BLOCKS + " 个块。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "用 Markdown 新建或覆盖 .docx");
        JsonObject props = new JsonObject();
        props.add("path", stringProp("必填：目标 .docx 路径（相对路径以会话当前目录为基准，也可用绝对路径；已存在则覆盖）"));
        props.add("markdown", stringProp("Markdown 正文（支持标题/列表/表格/粗斜体/代码块/引用/分隔线/分页标记）"));
        props.add("title", stringProp("可选文档标题（居中 22pt 黑体）"));
        props.add("fontSize", numberProp("正文字号（pt），默认 11，范围 "
                + (int) MIN_FONT_SIZE + "-" + (int) MAX_FONT_SIZE));
        props.add("lineSpacing", numberProp("行距倍数，默认 1.5，范围 1.0-3.0"));
        props.add("firstLineIndent", boolProp("正文段落是否首行缩进 2 字符，默认 true"));
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("markdown");
        schema.add("required", required);
        return schema;
    }

    @Override
    public boolean isHighRisk(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) return false;
        Path p = resolvePath(args.get("path").getAsString());
        return p != null && Files.exists(p);
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) {
            return ToolResult.error("缺少 path 参数（字符串）");
        }
        if (!args.has("markdown") || args.get("markdown").isJsonNull()
                || !args.get("markdown").isJsonPrimitive()) {
            return ToolResult.error("缺少 markdown 参数（字符串）");
        }
        String rawPath = args.get("path").getAsString();
        Path path = resolvePath(rawPath);
        if (path == null) {
            return workspace() == null ? missingContext() : ToolResult.error("非法路径: " + rawPath);
        }
        try {
            DocxSupport.checkWritableExtension(path);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }
        if (Files.isDirectory(path)) return ToolResult.error("目标是目录，无法写入: " + path);
        ToolResult guard = guardWrite(args, path);
        if (guard != null) return guard;

        String markdown = args.get("markdown").getAsString();
        String title = args.has("title") && !args.get("title").isJsonNull()
                ? args.get("title").getAsString().trim() : null;
        if ((markdown == null || markdown.trim().isEmpty())
                && (title == null || title.isEmpty())) {
            return ToolResult.error("markdown 不能为空（至少提供正文或 title）");
        }
        if (markdown != null && markdown.length() > DocxSupport.MAX_MARKDOWN_CHARS) {
            return ToolResult.error("Markdown 内容过长（" + markdown.length() + " 字符，上限 "
                    + DocxSupport.MAX_MARKDOWN_CHARS + " 字符）");
        }

        DocxWriteOptions options = DocxWriteOptions.defaults();
        try {
            options.fontSize = doubleArg(args, "fontSize", options.fontSize,
                    MIN_FONT_SIZE, MAX_FONT_SIZE);
            options.lineSpacing = doubleArg(args, "lineSpacing", options.lineSpacing,
                    MIN_LINE_SPACING, MAX_LINE_SPACING);
            options.firstLineIndent = boolArg(args, "firstLineIndent", true);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }

        ReentrantLock[] lockHolder = new ReentrantLock[1];
        ToolResult lockError = acquirePathLock(path, lockHolder);
        if (lockError != null) return lockError;

        XWPFDocument doc = null;
        try {
            boolean existed = Files.exists(path);
            doc = new XWPFDocument();
            DocxSupport.applyA4Page(doc);
            if (title != null && !title.isEmpty()) {
                appendTitle(doc, title);
            }
            if (markdown != null && !markdown.trim().isEmpty()) {
                new DocxMarkdownWriter(doc, options).render(markdown);
            }
            DocxSupport.save(doc, path);
            return ToolResult.success("已" + (existed ? "覆盖" : "创建") + " " + path.toAbsolutePath()
                    + "（" + doc.getParagraphs().size() + " 个段落，"
                    + doc.getTables().size() + " 个表格）");
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("写入 Word 失败: " + DocxSupport.firstLine(e.getMessage()));
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Exception ignored) { }
            }
            releasePathLock(lockHolder);
        }
    }

    private static void appendTitle(XWPFDocument doc, String title) {
        XWPFParagraph p = doc.createParagraph();
        p.setAlignment(ParagraphAlignment.CENTER);
        p.setSpacingBefore(0);
        p.setSpacingAfter(240);
        p.setSpacingBetween(1.2);
        p.setKeepNext(true);
        CTPPr ppr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
        if (!ppr.isSetOutlineLvl()) {
            ppr.addNewOutlineLvl().setVal(BigInteger.ZERO);
        }
        XWPFRun r = p.createRun();
        r.setBold(true);
        r.setFontSize(22);
        r.setFontFamily("Arial", XWPFRun.FontCharRange.ascii);
        r.setFontFamily("Arial", XWPFRun.FontCharRange.hAnsi);
        r.setFontFamily("黑体", XWPFRun.FontCharRange.eastAsia);
        String t = DocxSupport.sanitizeText(title).replace('\n', ' ').trim();
        if (t.length() > 500) t = t.substring(0, 500);
        r.setText(t);
    }

    private static JsonObject stringProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "string");
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject numberProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "number");
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject boolProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "boolean");
        p.addProperty("description", desc);
        return p;
    }

    private static double doubleArg(JsonObject args, String name, double def,
                                    double min, double max) throws DocxException {
        if (!args.has(name) || args.get(name).isJsonNull()) return def;
        JsonElement e = args.get(name);
        double v;
        try {
            v = e.getAsDouble();
        } catch (RuntimeException ex) {
            throw new DocxException("参数 " + name + " 必须是数字");
        }
        if (Double.isNaN(v) || Double.isInfinite(v) || v < min || v > max) {
            throw new DocxException("参数 " + name + " 必须在 " + min + "-" + max + " 之间");
        }
        return v;
    }

    private static boolean boolArg(JsonObject args, String name, boolean def) {
        if (!args.has(name) || args.get(name).isJsonNull()) return def;
        try {
            JsonElement e = args.get(name);
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
            return Boolean.parseBoolean(e.getAsString().trim());
        } catch (RuntimeException ignored) {
            return def;
        }
    }
}
