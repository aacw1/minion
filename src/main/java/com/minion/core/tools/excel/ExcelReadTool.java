package com.minion.core.tools.excel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.db.MarkdownTable;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 读取 Excel 工作簿（.xlsx/.xls/.xlsm）为 Markdown 表格。
 * 首列是 Excel 行号、其余列头是 A/B/C…，方便模型随后用 ExcelEdit 改指定单元格或写公式。
 * 公式默认显示缓存值（formulas=true 显示公式文本）；数字按单元格格式渲染；超长单元格/输出预算均截断并提示。
 */
public class ExcelReadTool extends ExcelTool {

    public static final int DEFAULT_MAX_ROWS = 200;
    public static final int MAX_ROWS = 1000;
    public static final int DEFAULT_MAX_COLS = 50;
    public static final int MAX_COLS = 200;
    public static final int CELL_MAX = 200;
    public static final int FULL_CELL_MAX = 5000;
    public static final int CHAR_BUDGET = MarkdownTable.CHAR_BUDGET;

    public ExcelReadTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "ExcelRead"; }

    @Override
    public String description() {
        return "读取 Excel 工作簿（.xlsx / .xls / .xlsm）的单元格数据，返回带行号与列标的 Markdown 表格。"
                + "path 为文件路径（相对会话当前目录或绝对路径）；sheet 可选工作表名或 1-based 序号（缺省第一个）；"
                + "range 可选 A1 范围（如 A1:F20，缺省为已用区域）。"
                + "默认最多显示 " + DEFAULT_MAX_ROWS + " 行 × " + DEFAULT_MAX_COLS + " 列，"
                + "可用 maxRows/maxCols 调整（上限 " + MAX_ROWS + " × " + MAX_COLS + "）。"
                + "公式默认显示缓存值，formulas=true 显示公式文本；"
                + "单元格超 " + CELL_MAX + " 字符会截断，full=true 放宽到 " + FULL_CELL_MAX + " 字符。"
                + "输出超 " + CHAR_BUDGET + " 字符会提示用 range 分页。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("读取 Excel 工作簿为 Markdown 表格", new String[][]{
                {"path", "必填：Excel 文件路径（.xlsx / .xls / .xlsm；相对路径以会话当前目录为基准，也可用绝对路径）"},
                {"sheet", "工作表名或 1-based 序号；缺省第一个工作表"},
                {"range", "A1 范围，如 A1:F20 或 B2；缺省为已用区域"},
                {"maxRows", "最多显示行数，默认 " + DEFAULT_MAX_ROWS + "，上限 " + MAX_ROWS},
                {"maxCols", "最多显示列数，默认 " + DEFAULT_MAX_COLS + "，上限 " + MAX_COLS},
                {"formulas", "true 显示公式文本；默认显示缓存值"},
                {"full", "true 时单元格截断上限从 " + CELL_MAX + " 放宽到 " + FULL_CELL_MAX + " 字符"}
        }, new String[]{"path"});
        JsonObject props = schema.getAsJsonObject("properties");
        props.getAsJsonObject("maxRows").addProperty("type", "integer");
        props.getAsJsonObject("maxCols").addProperty("type", "integer");
        props.getAsJsonObject("formulas").addProperty("type", "boolean");
        props.getAsJsonObject("full").addProperty("type", "boolean");
        return schema;
    }

    @Override
    public boolean isHighRisk(JsonObject args) { return false; }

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
        if (Files.isDirectory(p)) return ToolResult.error("是目录，不是 Excel 文件: " + p);
        try {
            ExcelSupport.checkReadableExtension(p);
            long size = Files.size(p);
            if (size > ExcelSupport.MAX_READ_FILE_BYTES) {
                return ToolResult.error("Excel 文件过大（" + size + " 字节，上限 "
                        + ExcelSupport.MAX_READ_FILE_BYTES + " 字节）: " + p);
            }
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("无法读取文件属性: " + ExcelSupport.firstLine(e.getMessage()));
        }

        ToolResult guard = guardRead(args, p);
        if (guard != null) return guard;

        int maxRows;
        int maxCols;
        boolean formulas;
        boolean full;
        try {
            maxRows = intArg(args, "maxRows", DEFAULT_MAX_ROWS, MAX_ROWS);
            maxCols = intArg(args, "maxCols", DEFAULT_MAX_COLS, MAX_COLS);
            formulas = boolArg(args, "formulas");
            full = boolArg(args, "full");
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        }
        int cellMax = full ? FULL_CELL_MAX : CELL_MAX;

        ExcelSupport.CellRange range = null;
        if (args.has("range") && !args.get("range").isJsonNull()) {
            if (!args.get("range").isJsonPrimitive()) return ToolResult.error("range 必须是字符串");
            try {
                range = ExcelSupport.parseRange(args.get("range").getAsString());
            } catch (ExcelException e) {
                return ToolResult.error(e.getMessage());
            }
        }
        String sheetArg = null;
        if (args.has("sheet") && !args.get("sheet").isJsonNull()) {
            if (!args.get("sheet").isJsonPrimitive()) return ToolResult.error("sheet 必须是字符串或序号");
            sheetArg = args.get("sheet").getAsString();
        }

        Workbook wb = null;
        try {
            wb = ExcelSupport.open(p, true);
            if (wb.getNumberOfSheets() == 0) return ToolResult.error("工作簿没有工作表: " + p);
            Sheet sheet = ExcelSupport.selectSheet(wb, sheetArg);
            return ToolResult.success(render(wb, sheet, p, range,
                    maxRows, maxCols, formulas, full, cellMax));
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("读取 Excel 失败: " + ExcelSupport.firstLine(e.getMessage()));
        } finally {
            closeQuietly(wb);
        }
    }

    private String render(Workbook wb, Sheet sheet, Path path, ExcelSupport.CellRange requested,
                          int maxRows, int maxCols, boolean formulas, boolean full, int cellMax)
            throws ExcelException {
        int sheetLast = sheet.getLastRowNum();
        int firstRow;
        int dataLastRow;
        int firstCol;
        int dataLastCol;

        if (requested != null) {
            firstRow = requested.firstRow;
            dataLastRow = requested.lastRow;
            firstCol = requested.firstCol;
            dataLastCol = requested.lastCol;
        } else {
            if (sheetLast < 0) {
                return meta(wb, sheet, path)
                        + "（空工作表：没有任何行/单元格）";
            }
            int dataLast = ExcelSupport.lastDataRow(sheet);
            if (dataLast < 0) {
                return meta(wb, sheet, path)
                        + "（空工作表：没有任何行/单元格）";
            }
            firstRow = ExcelSupport.firstDataRow(sheet, 5000);
            if (firstRow < 0 || firstRow > dataLast) firstRow = Math.min(sheet.getFirstRowNum(), dataLast);
            dataLastRow = dataLast;
            int scanLast = Math.min(dataLastRow, firstRow + maxRows - 1);
            int minCol = Integer.MAX_VALUE;
            int maxCol = -1;
            for (int r = firstRow; r <= scanLast; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                short fc = row.getFirstCellNum();
                short lc = row.getLastCellNum();
                if (fc >= 0) minCol = Math.min(minCol, fc);
                if (lc > 0) maxCol = Math.max(maxCol, lc - 1);
            }
            if (maxCol < 0) {
                minCol = 0;
                maxCol = 0;
            }
            firstCol = minCol;
            dataLastCol = maxCol;
        }

        int displayLastRow = Math.min(dataLastRow, firstRow + maxRows - 1);
        int displayLastCol = Math.min(dataLastCol, firstCol + maxCols - 1);
        int actualCols = displayLastCol - firstCol + 1;

        List<String> columns = new ArrayList<String>();
        columns.add("行");
        for (int c = firstCol; c <= displayLastCol; c++) columns.add(ExcelSupport.columnLetter(c));

        List<List<String>> rows = new ArrayList<List<String>>();
        int charCount = columns.size() * 10 + 32;
        // 预留元信息/提示文案空间，保证最终输出尽量不超过 30000 字符入历史闸门
        int tableBudget = CHAR_BUDGET - 2000;
        int cutCells = 0;
        boolean budgetHit = false;
        int renderedLastRow = displayLastRow;
        boolean date1904 = ExcelSupport.isDate1904(wb);
        DataFormatter formatter = new DataFormatter(Locale.ROOT);

        for (int r = firstRow; r <= displayLastRow; r++) {
            Row row = sheet.getRow(r);
            List<String> line = new ArrayList<String>();
            line.add(String.valueOf(r + 1));
            int lineLen = 6;
            for (int c = firstCol; c <= displayLastCol; c++) {
                Cell cell = row == null ? null : row.getCell(c);
                String text = ExcelSupport.cellText(cell, formulas, formatter, date1904);
                if (text.length() > cellMax || MarkdownTable.escape(text).length() > cellMax) cutCells++;
                String shown = MarkdownTable.cell(text, cellMax);
                line.add(shown);
                lineLen += shown.length() + 3;
            }
            if (!rows.isEmpty() && charCount + lineLen > tableBudget) {
                budgetHit = true;
                renderedLastRow = r - 1;
                break;
            }
            rows.add(line);
            charCount += lineLen;
        }

        String dataRange = ExcelSupport.cellRef(firstRow, firstCol) + ":"
                + ExcelSupport.cellRef(dataLastRow, dataLastCol);
        String displayRange = ExcelSupport.cellRef(firstRow, firstCol) + ":"
                + ExcelSupport.cellRef(renderedLastRow, displayLastCol);

        StringBuilder sb = new StringBuilder();
        sb.append(meta(wb, sheet, path));
        sb.append("数据范围: ").append(dataRange);
        if (requested != null) sb.append("（指定）");
        sb.append("；显示范围: ").append(displayRange)
          .append("（").append(Math.max(0, renderedLastRow - firstRow + 1)).append(" 行 × ")
          .append(actualCols).append(" 列）\n");
        sb.append("公式: ").append(formulas ? "显示公式文本" : "显示缓存值（formulas=true 查看公式）")
          .append("；空单元格显示为空\n");
        sb.append(MarkdownTable.render(columns, rows));

        List<String> notes = new ArrayList<String>();
        if (budgetHit) {
            notes.add("输出接近 " + CHAR_BUDGET + " 字符上限，已在第 "
                    + (renderedLastRow + 1) + " 行提前截断；请用 range 或 maxRows/maxCols 分页");
        }
        if (renderedLastRow < dataLastRow) {
            notes.add("仅显示到第 " + (renderedLastRow + 1) + " 行（maxRows=" + maxRows
                    + "）；后续行请用 range 或 maxRows 分段读取");
        }
        if (displayLastCol < dataLastCol) {
            notes.add("仅显示到 " + ExcelSupport.columnLetter(displayLastCol) + " 列（maxCols="
                    + maxCols + "）；后续列请用 range 或 maxCols 分段读取");
        }
        if (cutCells > 0) {
            notes.add(cutCells + " 个单元格内容超长已截断"
                    + (full ? "" : "；需要全文请设 full=true（上限 " + FULL_CELL_MAX + " 字符）"));
        }
        if (!notes.isEmpty()) {
            sb.append('\n');
            for (String n : notes) sb.append("\n提示: ").append(n);
        }
        return sb.toString();
    }

    private String meta(Workbook wb, Sheet sheet, Path path) {
        return "文件: " + path.toAbsolutePath()
                + "（" + ExcelSupport.extension(path).replace(".", "") + "，共 "
                + wb.getNumberOfSheets() + " 个工作表: " + ExcelSupport.sheetNamesText(wb) + "）\n"
                + "工作表: " + sheet.getSheetName() + "（第 "
                + ExcelSupport.sheetNumber(wb, sheet) + "/" + wb.getNumberOfSheets() + " 个）\n";
    }

    private static int intArg(JsonObject args, String name, int def, int max) throws ExcelException {
        if (!args.has(name) || args.get(name).isJsonNull()) return def;
        int v;
        try {
            v = args.get(name).getAsInt();
        } catch (RuntimeException e) {
            throw new ExcelException("参数 " + name + " 必须是整数");
        }
        if (v <= 0) throw new ExcelException("参数 " + name + " 必须大于 0");
        return Math.min(v, max);
    }

    private static boolean boolArg(JsonObject args, String name) {
        if (!args.has(name) || args.get(name).isJsonNull()) return false;
        try {
            JsonElement e = args.get(name);
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
            return Boolean.parseBoolean(e.getAsString().trim());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void closeQuietly(Workbook wb) {
        if (wb == null) return;
        try {
            wb.close();
        } catch (Exception ignored) { }
    }
}
