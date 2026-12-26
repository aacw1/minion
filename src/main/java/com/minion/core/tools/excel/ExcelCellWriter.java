package com.minion.core.tools.excel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Workbook;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * JSON 单元格值 → POI Cell：字符串/数字/布尔/null、公式（= 开头或 {"formula":...}）、
 * 日期（{"date":...}/{"dateTime":...}）与强制文本（{"text":...}）。
 * 同时对上限、XML 非法控制字符与公式注入（DDE / 外部工作簿引用）做校验。
 */
final class ExcelCellWriter {

    /** 只读报表允许的公式函数：纯计算/文本/查找，不包含任何外联、组件、跳转或宏调用。 */
    private static final java.util.Set<String> ALLOWED_FORMULA_FUNCTIONS =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "SUM", "AVERAGE", "COUNT", "COUNTA", "COUNTBLANK", "COUNTIF", "COUNTIFS",
                    "SUMIF", "SUMIFS", "AVERAGEIF", "AVERAGEIFS", "MIN", "MAX", "ABS", "INT", "MOD",
                    "POWER", "SQRT", "ROUND", "ROUNDUP", "ROUNDDOWN", "CEILING", "FLOOR",
                    "IF", "IFERROR", "IFNA", "AND", "OR", "NOT", "ISBLANK", "ISNUMBER", "ISTEXT",
                    "LEN", "LEFT", "RIGHT", "MID", "TRIM", "UPPER", "LOWER", "CONCATENATE", "TEXT",
                    "TODAY", "NOW", "DATE", "YEAR", "MONTH", "DAY", "HOUR", "MINUTE", "SECOND",
                    "INDEX", "MATCH", "VLOOKUP", "HLOOKUP", "ROW", "ROWS", "COLUMN", "COLUMNS"));
    private static final java.util.regex.Pattern FORMULA_CALL = java.util.regex.Pattern.compile(
            "([A-Za-z_][A-Za-z0-9_.]*)\\s*\\(");

    private final CellStyle dateStyle;
    private final CellStyle dateTimeStyle;

    ExcelCellWriter(Workbook wb) {
        this.dateStyle = wb.createCellStyle();
        this.dateStyle.setDataFormat(wb.createDataFormat().getFormat("yyyy-mm-dd"));
        this.dateTimeStyle = wb.createCellStyle();
        this.dateTimeStyle.setDataFormat(wb.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
    }

    void write(Cell cell, JsonElement value) throws ExcelException {
        if (value == null || value.isJsonNull()) {
            cell.setBlank();
            return;
        }
        if (value.isJsonPrimitive()) {
            JsonPrimitive p = value.getAsJsonPrimitive();
            if (p.isBoolean()) {
                cell.setCellValue(p.getAsBoolean());
                return;
            }
            if (p.isNumber()) {
                double d = p.getAsDouble();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new ExcelException("数字单元格不能是 NaN/Infinity");
                }
                cell.setCellValue(d);
                return;
            }
            String s = p.getAsString();
            writeTextOrFormula(cell, s);
            return;
        }
        if (value.isJsonObject()) {
            writeObject(cell, value.getAsJsonObject());
            return;
        }
        throw new ExcelException("不支持的单元格值类型（仅支持字符串/数字/布尔/null/对象）");
    }

    private void writeObject(Cell cell, JsonObject o) throws ExcelException {
        if (o.has("formula")) {
            setFormula(cell, asString(o.get("formula"), "formula"));
            return;
        }
        if (o.has("date")) {
            LocalDate d = parseDate(asString(o.get("date"), "date"));
            cell.setCellValue(d);
            cell.setCellStyle(dateStyle);
            return;
        }
        if (o.has("dateTime") || o.has("datetime")) {
            JsonElement e = o.has("dateTime") ? o.get("dateTime") : o.get("datetime");
            LocalDateTime dt = parseDateTime(asString(e, "dateTime"));
            cell.setCellValue(dt);
            cell.setCellStyle(dateTimeStyle);
            return;
        }
        if (o.has("text")) {
            writeText(cell, asString(o.get("text"), "text"));
            return;
        }
        throw new ExcelException("对象单元格只支持 formula / date / dateTime / text 字段");
    }

    private static String asString(JsonElement e, String field) throws ExcelException {
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            throw new ExcelException("{" + field + "} 必须是字符串");
        }
        return e.getAsString();
    }

    private void writeTextOrFormula(Cell cell, String s) throws ExcelException {
        if (s == null || s.isEmpty()) {
            cell.setBlank();
            return;
        }
        if (s.startsWith("=")) {
            setFormula(cell, s);
            return;
        }
        writeText(cell, s);
    }

    private static void setFormula(Cell cell, String raw) throws ExcelException {
        String formula = normalizeFormula(raw);
        try {
            cell.setCellFormula(formula);
        } catch (RuntimeException e) {
            throw new ExcelException("公式非法（" + ExcelSupport.firstLine(e.getMessage()) + "）: =" + formula);
        }
    }

    private void writeText(Cell cell, String s) throws ExcelException {
        if (s == null || s.isEmpty()) {
            cell.setBlank();
            return;
        }
        if (s.length() > ExcelSupport.MAX_CELL_TEXT) {
            throw new ExcelException("单元格文本超过 Excel 上限 " + ExcelSupport.MAX_CELL_TEXT
                    + " 字符（实际 " + s.length() + "），请拆分到多个单元格");
        }
        checkXmlChars(s);
        cell.setCellValue(s);
    }

    /** 公式去前导 =、限长并拒绝 DDE / 外部工作簿引用（模型可能被网页内容注入） */
    static String normalizeFormula(String raw) throws ExcelException {
        if (raw == null) throw new ExcelException("公式不能为空");
        String s = raw.trim();
        if (s.startsWith("=")) s = s.substring(1);
        if (s.isEmpty()) throw new ExcelException("公式不能为空");
        if (s.length() > ExcelSupport.MAX_FORMULA_TEXT) {
            throw new ExcelException("公式超过 " + ExcelSupport.MAX_FORMULA_TEXT + " 字符上限");
        }
        if (s.indexOf('|') >= 0) {
            throw new ExcelException("公式包含 DDE 竖线字符，已拒绝（安全限制）");
        }
        if (s.indexOf('[') >= 0 || s.indexOf(']') >= 0) {
            throw new ExcelException("公式包含外部工作簿引用（[ ]），已拒绝（安全限制）");
        }
        java.util.regex.Matcher fm = FORMULA_CALL.matcher(s);
        while (fm.find()) {
            String fn = fm.group(1).toUpperCase(java.util.Locale.ROOT);
            if (fn.startsWith("_XLFN.")) fn = fn.substring(6);
            if (fn.startsWith("_XLWS.")) fn = fn.substring(6);
            if (!ALLOWED_FORMULA_FUNCTIONS.contains(fn)) {
                throw new ExcelException("公式函数不在安全白名单内，已拒绝: " + fm.group(1)
                        + "（仅允许纯计算/文本/查找函数）");
            }
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                throw new ExcelException("公式包含 Excel 不支持的控制字符");
            }
        }
        return s;
    }

    private static void checkXmlChars(String s) throws ExcelException {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\n' && c != '\r') || c == 0xFFFE || c == 0xFFFF) {
                throw new ExcelException("单元格包含 Excel 不支持的控制字符（U+"
                        + String.format("%04X", (int) c) + "）");
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    throw new ExcelException("单元格包含不完整的 Unicode 代理对");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new ExcelException("单元格包含不完整的 Unicode 代理对");
            }
        }
    }

    static LocalDate parseDate(String raw) throws ExcelException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) throw new ExcelException("日期不能为空");
        try {
            return LocalDate.parse(s, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException ignored) { }
        String[] patterns = {"yyyy/M/d", "yyyy-M-d", "yyyyMMdd"};
        for (String p : patterns) {
            try {
                return LocalDate.parse(s, DateTimeFormatter.ofPattern(p));
            } catch (DateTimeParseException ignored) { }
        }
        throw new ExcelException("无法解析日期: " + raw + "（示例 2026-01-02 / 2026/1/2）");
    }

    static LocalDateTime parseDateTime(String raw) throws ExcelException {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) throw new ExcelException("日期时间不能为空");
        try {
            return LocalDateTime.parse(s.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException ignored) { }
        String[] patterns = {"yyyy-M-d H:mm:ss", "yyyy-M-d H:mm", "yyyy/M/d H:mm:ss",
                "yyyy/M/d H:mm", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"};
        for (String p : patterns) {
            try {
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern(p));
            } catch (DateTimeParseException ignored) { }
        }
        // 只给日期时按当天 00:00 处理
        try {
            return parseDate(s).atStartOfDay();
        } catch (ExcelException ignored) { }
        throw new ExcelException("无法解析日期时间: " + raw
                + "（示例 2026-01-02 13:30:00 / 2026-01-02T13:30:00）");
    }

    /** 估算单元格展示宽度（公式按文本长度；日期按固定宽度） */
    static int displayWidth(JsonElement value) {
        if (value == null || value.isJsonNull()) return 0;
        if (value.isJsonPrimitive()) {
            JsonPrimitive p = value.getAsJsonPrimitive();
            if (p.isBoolean()) return 5;
            String s = p.getAsString();
            if (s.startsWith("=")) return Math.min(60, ExcelSupport.displayWidth(s) + 2);
            return ExcelSupport.displayWidth(s);
        }
        if (value.isJsonObject()) {
            JsonObject o = value.getAsJsonObject();
            if (o.has("date")) return 10;
            if (o.has("dateTime") || o.has("datetime")) return 19;
            if (o.has("formula")) return Math.min(60, ExcelSupport.displayWidth(o.get("formula").getAsString()) + 2);
            if (o.has("text")) return ExcelSupport.displayWidth(o.get("text").getAsString());
        }
        return 0;
    }
}
