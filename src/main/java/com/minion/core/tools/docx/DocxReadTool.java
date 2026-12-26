package com.minion.core.tools.docx;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFSDT;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 读取 .docx：正文段落/标题/列表/表格 → Markdown，可选页眉页脚。
 * 标题优先读段落 outlineLvl（对生成文档与 Word 标题样式都有效），其次读样式 ID/名称。
 */
public class DocxReadTool extends DocxTool {

    public static final int DEFAULT_MAX_CHARS = DocxSupport.MAX_OUTPUT_CHARS;
    public static final int MIN_MAX_CHARS = 1000;
    public static final int MAX_MAX_CHARS = 50000;

    private static final Pattern HEADING_STYLE =
            Pattern.compile("^(?:heading|标题|標題)([1-9])$");

    public DocxReadTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "DocxRead"; }

    @Override
    public String description() {
        return "读取 Word 文档（.docx）的正文、标题、列表与表格，返回带结构的 Markdown。"
                + "path 为文件路径（相对会话当前目录或绝对路径）；includeHeaderFooter=true 时附带页眉/页脚文本；"
                + "maxChars 控制输出上限（默认 " + DEFAULT_MAX_CHARS + "，最大 " + MAX_MAX_CHARS + "）。"
                + "标题输出 #…######，列表保留项目/编号，表格输出 GFM 表格（表头行）。"
                + "读取不修改文件；旧版 .doc 与含宏 .docm 不支持，请先另存为 .docx。"
                + "输出超限会截断并提示，可用 maxChars 调大或分段查看。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "读取 .docx 为 Markdown 结构");
        JsonObject props = new JsonObject();
        props.add("path", stringProp("必填：Word 文件路径（.docx；相对路径以会话当前目录为基准，也可用绝对路径）"));
        props.add("includeHeaderFooter", boolProp("是否附带页眉/页脚文本，默认 false"));
        props.add("maxChars", intProp("输出字符上限，默认 " + DEFAULT_MAX_CHARS
                + "，范围 " + MIN_MAX_CHARS + "-" + MAX_MAX_CHARS));
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);
        return schema;
    }

    @Override public boolean isHighRisk(JsonObject args) { return false; }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) {
            return ToolResult.error("缺少 path 参数（字符串）");
        }
        String rawPath = args.get("path").getAsString();
        Path p = resolvePath(rawPath);
        if (p == null) {
            return workspace() == null ? missingContext() : ToolResult.error("非法路径: " + rawPath);
        }
        if (!Files.exists(p)) return fileNotFound(p);
        if (Files.isDirectory(p)) return ToolResult.error("是目录，不是 Word 文件: " + p);
        try {
            DocxSupport.checkReadableExtension(p);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }
        ToolResult guard = guardRead(args, p);
        if (guard != null) return guard;

        int maxChars;
        boolean includeHeaderFooter;
        try {
            maxChars = intArg(args, "maxChars", DEFAULT_MAX_CHARS, MIN_MAX_CHARS, MAX_MAX_CHARS);
            includeHeaderFooter = boolArg(args, "includeHeaderFooter", false);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        }

        XWPFDocument doc = null;
        try {
            doc = DocxSupport.open(p, false);
            String text = render(doc, p, maxChars, includeHeaderFooter);
            return ToolResult.success(text);
        } catch (DocxException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("读取 Word 失败: " + DocxSupport.firstLine(e.getMessage()));
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Exception ignored) { }
            }
        }
    }

    private String render(XWPFDocument doc, Path path, int maxChars, boolean includeHeaderFooter) {
        StringBuilder sb = new StringBuilder();
        List<XWPFParagraph> paragraphs = doc.getParagraphs();
        List<XWPFTable> tables = doc.getTables();
        sb.append("文件: ").append(path.toAbsolutePath())
          .append("（").append(paragraphs.size()).append(" 个段落，")
          .append(tables.size()).append(" 个表格）\n\n");

        Map<String, Integer> ordered = new HashMap<String, Integer>();
        ReadState state = new ReadState();
        int paragraphCount = 0;
        int tableCount = 0;
        boolean truncated = false;
        XWPFStyles styles = doc.getStyles();

        for (IBodyElement element : doc.getBodyElements()) {
            if (sb.length() > maxChars + 2000) {
                truncated = true;
                break;
            }
            if (element instanceof XWPFParagraph) {
                paragraphCount++;
                if (paragraphCount > DocxSupport.MAX_PARAGRAPHS) {
                    truncated = true;
                    break;
                }
                appendParagraph(sb, (XWPFParagraph) element, styles, ordered, state);
            } else if (element instanceof XWPFTable) {
                flushList(sb, state);
                tableCount++;
                appendTable(sb, (XWPFTable) element, tableCount);
            } else if (element instanceof XWPFSDT) {
                flushList(sb, state);
                String sdt = ((XWPFSDT) element).getContent() == null
                        ? "" : ((XWPFSDT) element).getContent().getText();
                if (sdt != null && !sdt.trim().isEmpty()) {
                    sb.append(DocxSupport.markdownParagraph(sdt.trim())).append("\n\n");
                }
            }
        }
        flushList(sb, state);

        if (includeHeaderFooter) {
            appendHeaderFooter(sb, doc.getHeaderList(), "页眉");
            appendHeaderFooter(sb, doc.getFooterList(), "页脚");
        }
        if (truncated) {
            sb.append("\n…（正文段落/输出已截断：达到 ").append(maxChars)
              .append(" 字符或段落上限，请用 maxChars 调整）\n");
        }
        return cap(sb.toString(), maxChars);
    }

    private void appendParagraph(StringBuilder sb, XWPFParagraph p, XWPFStyles styles,
                                 Map<String, Integer> ordered, ReadState state) {
        String text = p.getText();
        if (text == null || text.trim().isEmpty()) return;

        BigInteger numId = p.getNumID();
        if (numId != null && numId.signum() > 0) {
            int level = 0;
            try {
                BigInteger ilvl = p.getNumIlvl();
                if (ilvl != null) level = Math.max(0, Math.min(8, ilvl.intValue()));
            } catch (RuntimeException ignored) { }
            // 生成文档的嵌套列表用段落缩进表达层级（numbering level 仍为 0），按缩进回推
            if (level == 0) {
                try {
                    int left = p.getIndentationLeft();
                    if (left > 900) level = Math.min(8, (left - 720) / 360);
                } catch (RuntimeException ignored) { }
            }
            String fmt = p.getNumFmt();
            String prefix;
            if (fmt != null && fmt.toLowerCase(Locale.ROOT).contains("bullet")) {
                prefix = "- ";
            } else {
                String key = numId + ":" + level;
                Integer n = ordered.get(key);
                int value = n == null ? 1 : n + 1;
                ordered.put(key, value);
                prefix = value + ". ";
            }
            sb.append(repeat("  ", level)).append(prefix)
              .append(DocxSupport.markdownParagraph(text.trim())).append('\n');
            state.listOpen = true;
            return;
        }

        flushList(sb, state);
        int level = headingLevel(p, styles);
        if (level > 0) {
            sb.append(repeat('#', level)).append(' ')
              .append(DocxSupport.markdownParagraph(text.trim())).append("\n\n");
        } else {
            sb.append(DocxSupport.markdownParagraph(text.trim())).append("\n\n");
        }
    }

    /** 连续列表项之间不空行；列表结束（遇到非列表块）时补一个空行 */
    private static void flushList(StringBuilder sb, ReadState state) {
        if (state.listOpen) {
            sb.append('\n');
            state.listOpen = false;
        }
    }

    private void appendTable(StringBuilder sb, XWPFTable table, int tableNo) {
        List<XWPFTableRow> rows = table.getRows();
        if (rows.isEmpty()) return;
        int cols = 0;
        for (XWPFTableRow row : rows) {
            cols = Math.max(cols, row.getTableCells().size());
        }
        if (cols == 0) return;
        int shownRows = Math.min(rows.size(), DocxSupport.MAX_TABLE_ROWS);
        int shownCols = Math.min(cols, DocxSupport.MAX_TABLE_COLS);
        sb.append("**表 ").append(tableNo).append("**（").append(rows.size())
          .append(" 行 × ").append(cols).append(" 列）\n\n");

        for (int r = 0; r < shownRows; r++) {
            XWPFTableRow row = rows.get(r);
            sb.append('|');
            for (int c = 0; c < shownCols; c++) {
                String value = "";
                if (c < row.getTableCells().size()) {
                    XWPFTableCell cell = row.getCell(c);
                    value = cell == null ? "" : cell.getText();
                }
                sb.append(' ').append(DocxSupport.markdownCell(value, DocxSupport.READ_CELL_MAX)).append(" |");
            }
            sb.append('\n');
            if (r == 0) {
                sb.append('|');
                for (int c = 0; c < shownCols; c++) sb.append(" --- |");
                sb.append('\n');
            }
        }
        if (shownRows < rows.size() || shownCols < cols) {
            sb.append("\n（表格已截断：最多显示 ").append(DocxSupport.MAX_TABLE_ROWS)
              .append(" 行 × ").append(DocxSupport.MAX_TABLE_COLS).append(" 列）\n");
        }
        sb.append('\n');
    }

    private void appendHeaderFooter(StringBuilder sb, List<?> list, String label) {
        if (list == null || list.isEmpty()) return;
        for (Object o : list) {
            String text;
            if (o instanceof XWPFHeader) text = ((XWPFHeader) o).getText();
            else if (o instanceof XWPFFooter) text = ((XWPFFooter) o).getText();
            else continue;
            if (text == null || text.trim().isEmpty()) continue;
            sb.append("=== ").append(label).append(" ===\n")
              .append(DocxSupport.markdownParagraph(text.trim())).append("\n\n");
        }
    }

    private static int headingLevel(XWPFParagraph p, XWPFStyles styles) {
        try {
            CTPPr ppr = p.getCTP().getPPr();
            if (ppr != null && ppr.getOutlineLvl() != null
                    && ppr.getOutlineLvl().getVal() != null) {
                int v = ppr.getOutlineLvl().getVal().intValue();
                if (v >= 0 && v <= 8) return Math.min(6, v + 1);
            }
        } catch (RuntimeException ignored) { }
        String id = p.getStyleID();
        if (id == null || id.trim().isEmpty()) id = p.getStyle();
        int level = parseHeadingStyle(id);
        if (level == 0 && styles != null && id != null) {
            try {
                XWPFStyle style = styles.getStyle(id);
                if (style != null) level = parseHeadingStyle(style.getName());
            } catch (RuntimeException ignored) { }
        }
        return level;
    }

    private static int parseHeadingStyle(String raw) {
        if (raw == null) return 0;
        String n = raw.toLowerCase(Locale.ROOT)
                .replace(" ", "").replace("-", "").replace("_", "");
        if (n.equals("title")) return 1;
        if (n.equals("subtitle")) return 2;
        if (n.matches("[1-9]")) return Integer.parseInt(n);
        Matcher m = HEADING_STYLE.matcher(n);
        if (m.matches()) return Integer.parseInt(m.group(1));
        return 0;
    }

    private static String repeat(String s, int n) {
        if (n <= 0) return "";
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    private static String cap(String text, int max) {
        if (text.length() <= max) return text;
        String note = "\n\n…（输出超过 " + max + " 字符已截断；请调大 maxChars 或分段读取）";
        int cut = Math.max(0, max - note.length());
        return text.substring(0, cut) + note;
    }

    private static final class ReadState {
        boolean listOpen;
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

    private static int intArg(JsonObject args, String name, int def, int min, int max)
            throws DocxException {
        if (!args.has(name) || args.get(name).isJsonNull()) return def;
        int v;
        try {
            v = args.get(name).getAsInt();
        } catch (RuntimeException e) {
            throw new DocxException("参数 " + name + " 必须是整数");
        }
        if (v < min || v > max) {
            throw new DocxException("参数 " + name + " 必须在 " + min + "-" + max + " 之间");
        }
        return v;
    }

    private static boolean boolArg(JsonObject args, String name, boolean def) {
        if (!args.has(name) || args.get(name).isJsonNull()) return def;
        try {
            if (args.get(name).getAsJsonPrimitive().isBoolean()) {
                return args.get(name).getAsBoolean();
            }
            return Boolean.parseBoolean(args.get(name).getAsString().trim());
        } catch (RuntimeException ignored) {
            return def;
        }
    }
}
