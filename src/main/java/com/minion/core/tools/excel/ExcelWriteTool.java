package com.minion.core.tools.excel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 新建/覆盖 .xlsx 工作簿：多工作表、表头样式、列宽、公式与日期单元格。
 * 覆盖已存在文件属高危操作；写入先落同目录临时文件再原子替换，失败不破坏原文件。
 */
public class ExcelWriteTool extends ExcelTool {

    public ExcelWriteTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "ExcelWrite"; }

    @Override
    public String description() {
        return "新建或覆盖 .xlsx 工作簿。path 为目标文件；sheets 为工作表数组（1-"
                + ExcelSupport.MAX_WRITE_SHEETS + " 个），每项 {name, rows, header, autoWidth}，"
                + "rows 是二维数组。单元格值：字符串/数字/布尔/null 直接写；以 = 开头的字符串按公式；"
                + "对象形式支持 {\"formula\":\"SUM(B2:B10)\"}、{\"text\":\"=字面量\"}、"
                + "{\"date\":\"2026-01-02\"}、{\"dateTime\":\"2026-01-02 13:30:00\"}。"
                + "编号/前导零/超长数字请用字符串写入（数字会按 Excel 数值精度存储）。"
                + "header 默认 true（首行加粗浅灰、冻结首行）；autoWidth 默认 true。"
                + "公式会计算缓存值，生成后可直接用 ExcelRead 读取。"
                + "只支持 .xlsx（不写 .xls/.xlsm）；覆盖已有文件可能需确认。"
                + "上限：" + ExcelSupport.MAX_WRITE_ROWS + " 行/表、"
                + ExcelSupport.MAX_WRITE_COLS + " 列/表、"
                + ExcelSupport.MAX_WRITE_CELLS + " 单元格/次。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "新建或覆盖 .xlsx 工作簿");

        JsonObject props = new JsonObject();
        props.add("path", stringProp("必填：目标 .xlsx 路径（相对路径以会话当前目录为基准，也可用绝对路径；已存在则覆盖）"));
        props.add("sheets", sheetsSchema());
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("sheets");
        schema.add("required", required);
        return schema;
    }

    private static JsonObject stringProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "string");
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject sheetsSchema() {
        JsonObject sheets = new JsonObject();
        sheets.addProperty("type", "array");
        sheets.addProperty("description", "工作表数组（至少 1 个）");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject p = new JsonObject();
        p.add("name", stringProp("工作表名（缺省 Sheet1/Sheet2…；不可重复）"));
        JsonObject rows = new JsonObject();
        rows.addProperty("type", "array");
        rows.addProperty("description", "二维数组：每个元素是一行，行内元素是单元格值");
        JsonObject row = new JsonObject();
        row.addProperty("type", "array");
        rows.add("items", row);
        p.add("rows", rows);
        p.add("header", boolProp("首行是否作为表头加粗/冻结，默认 true"));
        p.add("autoWidth", boolProp("是否按内容估算列宽，默认 true"));
        item.add("properties", p);
        JsonArray req = new JsonArray();
        req.add("rows");
        item.add("required", req);
        sheets.add("items", item);
        return sheets;
    }

    private static JsonObject boolProp(String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "boolean");
        p.addProperty("description", desc);
        return p;
    }

    @Override
    public boolean isHighRisk(JsonObject args) {
        if (args == null || !args.has("path")) return false;
        Path p = resolvePath(args.get("path").getAsString());
        return p != null && Files.exists(p);
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) {
            return ToolResult.error("缺少 path 参数（字符串）");
        }
        if (!args.has("sheets") || !args.get("sheets").isJsonArray()) {
            return ToolResult.error("缺少 sheets 参数（工作表数组）");
        }
        String rawPath = args.get("path").getAsString();
        Path path = resolvePath(rawPath);
        if (path == null) {
            return workspace() == null ? missingContext() : ToolResult.error("非法路径: " + rawPath);
        }
        try {
            ExcelSupport.checkWritableExtension(path);
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        }
        if (Files.isDirectory(path)) return ToolResult.error("目标是目录，无法写入: " + path);
        ToolResult guard = guardWrite(args, path);
        if (guard != null) return guard;

        JsonArray sheets = args.getAsJsonArray("sheets");
        if (sheets.size() == 0) return ToolResult.error("sheets 至少需要一个工作表");
        if (sheets.size() > ExcelSupport.MAX_WRITE_SHEETS) {
            return ToolResult.error("工作表数量超上限 " + ExcelSupport.MAX_WRITE_SHEETS
                    + "（实际 " + sheets.size() + "）");
        }

        ReentrantLock[] lockHolder = new ReentrantLock[1];
        ToolResult lockError = acquirePathLock(path, lockHolder);
        if (lockError != null) return lockError;
        Workbook wb = null;
        try {
            boolean existed = Files.exists(path);
            wb = new XSSFWorkbook();
            ExcelCellWriter cellWriter = new ExcelCellWriter(wb);
            CellStyle headerStyle = headerStyle(wb);
            Set<String> usedNames = new HashSet<String>();
            List<String> writtenNames = new ArrayList<String>();
            int totalCells = 0;
            int totalRows = 0;

            for (int i = 0; i < sheets.size(); i++) {
                if (!sheets.get(i).isJsonObject()) {
                    return ToolResult.error("sheets[" + i + "] 必须是对象");
                }
                JsonObject spec = sheets.get(i).getAsJsonObject();
                String name = spec.has("name") && !spec.get("name").isJsonNull()
                        ? spec.get("name").getAsString().trim() : "Sheet" + (i + 1);
                ExcelSupport.validateSheetName(name);
                String key = name.toLowerCase(Locale.ROOT);
                if (!usedNames.add(key)) return ToolResult.error("工作表名重复: " + name);
                if (!spec.has("rows") || !spec.get("rows").isJsonArray()) {
                    return ToolResult.error("工作表 " + name + " 缺少 rows 数组");
                }
                JsonArray rows = spec.getAsJsonArray("rows");
                if (rows.size() > ExcelSupport.MAX_WRITE_ROWS) {
                    return ToolResult.error("工作表 " + name + " 行数超上限 "
                            + ExcelSupport.MAX_WRITE_ROWS + "（实际 " + rows.size() + "）");
                }
                boolean header = !spec.has("header") || spec.get("header").isJsonNull()
                        || bool(spec.get("header"), true);
                boolean autoWidth = !spec.has("autoWidth") || spec.get("autoWidth").isJsonNull()
                        || bool(spec.get("autoWidth"), true);

                Sheet sheet = wb.createSheet(name);
                int[] widths = new int[ExcelSupport.MAX_WRITE_COLS];
                int maxCols = 0;
                for (int r = 0; r < rows.size(); r++) {
                    if (!rows.get(r).isJsonArray()) {
                        return ToolResult.error("工作表 " + name + " 第 " + (r + 1) + " 行不是数组");
                    }
                    JsonArray rowValues = rows.get(r).getAsJsonArray();
                    if (rowValues.size() > ExcelSupport.MAX_WRITE_COLS) {
                        return ToolResult.error("工作表 " + name + " 第 " + (r + 1) + " 行超过 "
                                + ExcelSupport.MAX_WRITE_COLS + " 列");
                    }
                    totalCells += rowValues.size();
                    if (totalCells > ExcelSupport.MAX_WRITE_CELLS) {
                        return ToolResult.error("单元格总数超过上限 " + ExcelSupport.MAX_WRITE_CELLS);
                    }
                    maxCols = Math.max(maxCols, rowValues.size());
                    Row row = sheet.createRow(r);
                    for (int c = 0; c < rowValues.size(); c++) {
                        Cell cell = row.createCell(c);
                        try {
                            cellWriter.write(cell, rowValues.get(c));
                        } catch (ExcelException e) {
                            return ToolResult.error("工作表 " + name + " 第 " + (r + 1)
                                    + " 行 " + ExcelSupport.columnLetter(c) + " 列（"
                                    + ExcelSupport.cellRef(r, c) + "）: " + e.getMessage());
                        }
                        widths[c] = Math.max(widths[c], ExcelCellWriter.displayWidth(rowValues.get(c)));
                    }
                }
                totalRows += rows.size();
                if (header && rows.size() > 0) {
                    Row headerRow = sheet.getRow(0);
                    for (int c = 0; c < maxCols; c++) {
                        Cell cell = headerRow.getCell(c);
                        if (cell == null) cell = headerRow.createCell(c);
                        cell.setCellStyle(headerStyle);
                    }
                    sheet.createFreezePane(0, 1);
                }
                if (autoWidth && maxCols > 0) {
                    for (int c = 0; c < maxCols; c++) {
                        int width = Math.max(8, Math.min(60, widths[c] + 2));
                        sheet.setColumnWidth(c, width * 256);
                    }
                }
                writtenNames.add(name);
            }

            // 计算并缓存公式结果（读回时无需打开 Excel 也能看到值）；不支持的函数不阻断保存
            try {
                wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            } catch (RuntimeException ignored) { }

            ExcelSupport.save(wb, path);
            return ToolResult.success("已" + (existed ? "覆盖" : "创建") + " " + path.toAbsolutePath()
                    + "（" + writtenNames.size() + " 个工作表: " + ExcelSupport.join(writtenNames, "、")
                    + "；共 " + totalRows + " 行 / " + totalCells + " 个单元格）");
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("写入 Excel 失败: " + ExcelSupport.firstLine(e.getMessage()));
        } finally {
            if (wb != null) {
                try {
                    wb.close();
                } catch (Exception ignored) { }
            }
            releasePathLock(lockHolder);
        }
    }

    private static CellStyle headerStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBottomBorderColor(IndexedColors.GREY_50_PERCENT.getIndex());
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        return style;
    }

    private static boolean bool(JsonElement e, boolean def) {
        try {
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
            return Boolean.parseBoolean(e.getAsString().trim());
        } catch (RuntimeException ignored) {
            return def;
        }
    }
}
