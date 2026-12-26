package com.minion.core.tools.excel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 就地修改已有 Excel（.xlsx / .xls）：按 A1 地址改单元格、追加行、按需新建工作表。
 * 未修改的单元格/样式/公式/其它工作表原样保留；保存走同目录临时文件 + 原子替换。
 * 修改现有文件恒为高危操作（覆盖确认由 ConfirmGate 统一处理）。
 */
public class ExcelEditTool extends ExcelTool {

    public ExcelEditTool(ToolContext ctx) { super(ctx); }

    @Override public String name() { return "ExcelEdit"; }

    @Override
    public String description() {
        return "修改已有 Excel 文件（.xlsx / .xls）并就地保存。path 为文件；sheet 为工作表名或 1-based 序号，"
                + "不存在时可设 createSheet=true 按名称新建。updates 数组 [{cell:\"B2\", value:...}] 按地址改单元格"
                + "（value 必须显式给出，null 表示清空）；append 是二维数组，追加到当前数据末行之后。"
                + "单元格值与 ExcelWrite 相同（字符串/数字/布尔/公式/日期对象）。"
                + "未修改的内容原样保留；autoWidth 默认 false（保留原列宽）。"
                + "修改已有文件可能需确认；不支持 .xlsm（会丢宏）。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "修改已有 Excel 文件并保存");

        JsonObject props = new JsonObject();
        props.add("path", stringProp("必填：已存在的 .xlsx / .xls 路径（相对路径以会话当前目录为基准，也可用绝对路径）"));
        props.add("sheet", stringProp("工作表名或 1-based 序号；配合 createSheet 可按名称新建"));
        props.add("updates", updatesSchema());
        JsonObject append = new JsonObject();
        append.addProperty("type", "array");
        append.addProperty("description", "追加行：二维数组，每个元素是一行；从当前数据末行之后开始写");
        JsonObject appendRow = new JsonObject();
        appendRow.addProperty("type", "array");
        append.add("items", appendRow);
        props.add("append", append);
        props.add("createSheet", boolProp("sheet 不存在时是否按名称新建，默认 false"));
        props.add("autoWidth", boolProp("是否按修改区域估算列宽，默认 false（保留原列宽）"));
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("sheet");
        schema.add("required", required);
        return schema;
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

    private static JsonObject updatesSchema() {
        JsonObject updates = new JsonObject();
        updates.addProperty("type", "array");
        updates.addProperty("description", "单元格修改列表；每项 {cell, value}（也接受 address）");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject p = new JsonObject();
        p.add("cell", stringProp("A1 地址，如 B2 / $C$3"));
        p.add("address", stringProp("cell 的别名"));
        JsonObject value = new JsonObject();
        value.addProperty("description", "新值；字符串/数字/布尔/null/公式/日期对象，规则同 ExcelWrite");
        p.add("value", value);
        item.add("properties", p);
        updates.add("items", item);
        return updates;
    }

    @Override
    public boolean isHighRisk(JsonObject args) { return true; }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("path") || !args.get("path").isJsonPrimitive()) {
            return ToolResult.error("缺少 path 参数（字符串）");
        }
        if (!args.has("sheet") || args.get("sheet").isJsonNull()
                || !args.get("sheet").isJsonPrimitive()) {
            return ToolResult.error("缺少 sheet 参数（工作表名或 1-based 序号）");
        }
        String rawPath = args.get("path").getAsString();
        Path path = resolvePath(rawPath);
        if (path == null) {
            return workspace() == null ? missingContext() : ToolResult.error("非法路径: " + rawPath);
        }
        if (!Files.exists(path)) return ToolResult.error("文件不存在: " + path);
        if (Files.isDirectory(path)) return ToolResult.error("是目录，不是 Excel 文件: " + path);
        try {
            ExcelSupport.checkEditableExtension(path);
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        }
        ToolResult guard = guardWrite(args, path);
        if (guard != null) return guard;

        String sheetArg = args.get("sheet").getAsString().trim();
        boolean createSheet = args.has("createSheet") && !args.get("createSheet").isJsonNull()
                && bool(args.get("createSheet"), false);
        boolean autoWidth = args.has("autoWidth") && !args.get("autoWidth").isJsonNull()
                && bool(args.get("autoWidth"), false);

        ReentrantLock[] lockHolder = new ReentrantLock[1];
        ToolResult lockError = acquirePathLock(path, lockHolder);
        if (lockError != null) return lockError;

        Workbook wb = null;
        try {
            wb = ExcelSupport.open(path, false);
            ExcelSupport.checkWorkbookFormat(wb, path);
            Sheet sheet;
            boolean created = false;
            try {
                sheet = ExcelSupport.selectSheet(wb, sheetArg);
            } catch (ExcelException e) {
                if (!createSheet || sheetArg.matches("[0-9]{1,6}")) return ToolResult.error(e.getMessage());
                ExcelSupport.validateSheetName(sheetArg);
                sheet = wb.createSheet(sheetArg);
                created = true;
            }

            if (args.has("updates") && !args.get("updates").isJsonNull()
                    && !args.get("updates").isJsonArray()) {
                return ToolResult.error("updates 必须是数组");
            }
            if (args.has("append") && !args.get("append").isJsonNull()
                    && !args.get("append").isJsonArray()) {
                return ToolResult.error("append 必须是二维数组");
            }
            JsonArray updates = args.has("updates") && args.get("updates").isJsonArray()
                    ? args.getAsJsonArray("updates") : null;
            JsonArray append = args.has("append") && args.get("append").isJsonArray()
                    ? args.getAsJsonArray("append") : null;
            int updateCount = updates == null ? 0 : updates.size();
            int appendCount = append == null ? 0 : append.size();
            if (updateCount == 0 && appendCount == 0 && !created) {
                return ToolResult.error("没有可执行的修改：请提供 updates 或 append，"
                        + "或设 createSheet=true 新建工作表");
            }
            if (updateCount > ExcelSupport.MAX_WRITE_CELLS) {
                return ToolResult.error("updates 数量超过上限 " + ExcelSupport.MAX_WRITE_CELLS);
            }
            if (append != null) {
                if (append.size() > ExcelSupport.MAX_WRITE_ROWS) {
                    return ToolResult.error("append 行数超过上限 " + ExcelSupport.MAX_WRITE_ROWS);
                }
                long totalCells = updateCount;
                for (int r = 0; r < append.size(); r++) {
                    if (!append.get(r).isJsonArray()) {
                        return ToolResult.error("append[" + r + "] 必须是数组");
                    }
                    JsonArray values = append.get(r).getAsJsonArray();
                    if (values.size() > ExcelSupport.MAX_WRITE_COLS) {
                        return ToolResult.error("append[" + r + "] 超过 " + ExcelSupport.MAX_WRITE_COLS + " 列");
                    }
                    totalCells += values.size();
                    if (totalCells > ExcelSupport.MAX_WRITE_CELLS) {
                        return ToolResult.error("本次修改单元格总数超过上限 " + ExcelSupport.MAX_WRITE_CELLS
                                + "（updates + append），请拆分批次");
                    }
                }
            }

            ExcelCellWriter cellWriter = new ExcelCellWriter(wb);
            Set<Integer> touchedCols = new LinkedHashSet<Integer>();

            if (updates != null) {
                for (int i = 0; i < updates.size(); i++) {
                    if (!updates.get(i).isJsonObject()) {
                        return ToolResult.error("updates[" + i + "] 必须是对象");
                    }
                    JsonObject u = updates.get(i).getAsJsonObject();
                    String addr = null;
                    if (u.has("cell") && !u.get("cell").isJsonNull()) {
                        addr = u.get("cell").getAsString();
                    } else if (u.has("address") && !u.get("address").isJsonNull()) {
                        addr = u.get("address").getAsString();
                    }
                    if (addr == null || addr.trim().isEmpty()) {
                        return ToolResult.error("updates[" + i + "] 缺少 cell/address");
                    }
                    if (!u.has("value")) {
                        return ToolResult.error("updates[" + i + "] 缺少 value（清空请显式传 null）");
                    }
                    ExcelSupport.CellRef ref;
                    try {
                        ref = ExcelSupport.parseCell(addr);
                    } catch (ExcelException e) {
                        return ToolResult.error("updates[" + i + "]: " + e.getMessage());
                    }
                    Row row = sheet.getRow(ref.row);
                    if (row == null) row = sheet.createRow(ref.row);
                    Cell cell = row.getCell(ref.col);
                    if (cell == null) cell = row.createCell(ref.col);
                    try {
                        cellWriter.write(cell, u.get("value"));
                    } catch (ExcelException e) {
                        return ToolResult.error("updates[" + i + "] " + addr + ": " + e.getMessage());
                    }
                    touchedCols.add(ref.col);
                }
            }

            int appended = 0;
            if (append != null && append.size() > 0) {
                if (append.size() > ExcelSupport.MAX_WRITE_ROWS) {
                    return ToolResult.error("append 行数超过上限 " + ExcelSupport.MAX_WRITE_ROWS);
                }
                int start = ExcelSupport.lastDataRow(sheet) + 1;
                for (int r = 0; r < append.size(); r++) {
                    if (!append.get(r).isJsonArray()) {
                        return ToolResult.error("append[" + r + "] 必须是数组");
                    }
                    JsonArray values = append.get(r).getAsJsonArray();
                    if (values.size() > ExcelSupport.MAX_WRITE_COLS) {
                        return ToolResult.error("append[" + r + "] 超过 " + ExcelSupport.MAX_WRITE_COLS + " 列");
                    }
                    int rowIdx = start + r;
                    if (rowIdx >= ExcelSupport.MAX_EXCEL_ROWS) {
                        return ToolResult.error("追加后行号超出 Excel 上限 " + ExcelSupport.MAX_EXCEL_ROWS);
                    }
                    Row row = sheet.createRow(rowIdx);
                    for (int c = 0; c < values.size(); c++) {
                        Cell cell = row.createCell(c);
                        try {
                            cellWriter.write(cell, values.get(c));
                        } catch (ExcelException e) {
                            return ToolResult.error("append[" + r + "] "
                                    + ExcelSupport.columnLetter(c) + " 列（"
                                    + ExcelSupport.cellRef(rowIdx, c) + "）: " + e.getMessage());
                        }
                        touchedCols.add(c);
                    }
                    appended++;
                }
            }

            // 修改值后全量重算公式缓存：否则依赖被改单元格的旧公式会保持过期值，
            // 紧接着用 ExcelRead 读到的就是旧结果。不支持的函数/失败时保留原缓存，不阻断保存。
            try {
                wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            } catch (RuntimeException ignored) { }

            if (autoWidth && !touchedCols.isEmpty()) {
                applyAutoWidth(wb, sheet, touchedCols);
            }

            ExcelSupport.save(wb, path);
            return ToolResult.success("已修改 " + path.toAbsolutePath()
                    + "（工作表 " + sheet.getSheetName()
                    + (created ? "，新建" : "")
                    + "；更新 " + updateCount + " 个单元格"
                    + (appended > 0 ? "，追加 " + appended + " 行" : "") + "）");
        } catch (ExcelException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error("修改 Excel 失败: " + ExcelSupport.firstLine(e.getMessage()));
        } finally {
            if (wb != null) {
                try {
                    wb.close();
                } catch (Exception ignored) { }
            }
            releasePathLock(lockHolder);
        }
    }

    private static void applyAutoWidth(Workbook wb, Sheet sheet, Set<Integer> cols) {
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        boolean date1904 = ExcelSupport.isDate1904(wb);
        int last = Math.min(sheet.getLastRowNum(), 5000);
        for (Integer col : cols) {
            if (col == null || col < 0 || col >= ExcelSupport.MAX_WRITE_COLS) continue;
            int width = 8;
            for (int r = 0; r <= last; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                Cell cell = row.getCell(col);
                if (cell == null) continue;
                String text = ExcelSupport.cellText(cell, false, formatter, date1904);
                width = Math.max(width, ExcelSupport.displayWidth(text));
            }
            sheet.setColumnWidth(col, Math.min(60, width + 2) * 256);
        }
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
