package com.minion.core.tools.excel;

import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Date1904Support;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Excel 工具纯函数/IO 支撑：A1 地址与范围解析、工作表定位、数字/日期/公式取值格式化、
 * 原子保存、扩展名与上限校验。
 */
public final class ExcelSupport {

    /** 读取文件大小上限（压缩包解压后可能更大，30MB 是普通报表的保守上限） */
    public static final long MAX_READ_FILE_BYTES = 30L * 1024 * 1024;
    /** 就地编辑文件大小上限：需整读进内存（避免 HSSF 持有文件句柄导致 Windows 无法原子覆盖） */
    public static final long MAX_EDIT_FILE_BYTES = 50L * 1024 * 1024;
    /** Excel 工作表硬上限 */
    public static final int MAX_EXCEL_ROWS = 1048576;
    public static final int MAX_EXCEL_COLS = 16384;
    /** 单元格文本硬上限 */
    public static final int MAX_CELL_TEXT = 32767;
    /** 公式长度上限（Excel 限制 8192） */
    public static final int MAX_FORMULA_TEXT = 8192;
    /** 写入总量上限（防一次生成超大文件把内存打爆） */
    public static final int MAX_WRITE_SHEETS = 20;
    public static final int MAX_WRITE_ROWS = 20000;
    public static final int MAX_WRITE_COLS = 200;
    public static final int MAX_WRITE_CELLS = 200000;

    private static final Pattern CELL_PATTERN =
            Pattern.compile("^\\$?([A-Za-z]{1,3})\\$?([1-9][0-9]{0,6})$");

    private ExcelSupport() { }

    /** A1 单元格（0-based 行列） */
    public static final class CellRef {
        public final int row;
        public final int col;

        CellRef(int row, int col) {
            this.row = row;
            this.col = col;
        }
    }

    /** A1:B10 范围（0-based、闭区间） */
    public static final class CellRange {
        public final int firstRow;
        public final int lastRow;
        public final int firstCol;
        public final int lastCol;

        CellRange(int firstRow, int lastRow, int firstCol, int lastCol) {
            this.firstRow = firstRow;
            this.lastRow = lastRow;
            this.firstCol = firstCol;
            this.lastCol = lastCol;
        }
    }

    /** 解析单 cell（支持 $A$1；不接受工作表前缀与范围） */
    public static CellRef parseCell(String text) throws ExcelException {
        if (text == null || text.trim().isEmpty()) throw new ExcelException("单元格地址不能为空");
        String s = text.trim();
        if (s.indexOf(':') >= 0) throw new ExcelException("单元格地址不能包含范围: " + s);
        if (s.indexOf('!') >= 0) throw new ExcelException("单元格地址不要带工作表前缀（用 sheet 参数指定）: " + s);
        Matcher m = CELL_PATTERN.matcher(s);
        if (!m.matches()) throw new ExcelException("非法单元格地址: " + s + "（示例 A1、$B$2）");
        int col = columnIndex(m.group(1));
        int row = Integer.parseInt(m.group(2)) - 1;
        checkBounds(row, col, s);
        return new CellRef(row, col);
    }

    /** 解析 A1:B10 / B2 范围（支持 $ 绝对引用） */
    public static CellRange parseRange(String text) throws ExcelException {
        if (text == null || text.trim().isEmpty()) throw new ExcelException("范围不能为空");
        String s = text.trim();
        if (s.indexOf('!') >= 0) throw new ExcelException("范围不要带工作表前缀（用 sheet 参数指定）: " + s);
        int idx = s.indexOf(':');
        if (idx < 0) {
            CellRef one = parseCell(s);
            return new CellRange(one.row, one.row, one.col, one.col);
        }
        if (s.indexOf(':', idx + 1) >= 0) throw new ExcelException("非法范围: " + s + "（只支持一个冒号）");
        CellRef a = parseCell(s.substring(0, idx));
        CellRef b = parseCell(s.substring(idx + 1));
        if (a.row > b.row || a.col > b.col) {
            throw new ExcelException("范围起点不能大于终点: " + s);
        }
        return new CellRange(a.row, b.row, a.col, b.col);
    }

    private static void checkBounds(int row, int col, String text) throws ExcelException {
        if (row < 0 || row >= MAX_EXCEL_ROWS) {
            throw new ExcelException("行号超出 Excel 上限（1-" + MAX_EXCEL_ROWS + "）: " + text);
        }
        if (col < 0 || col >= MAX_EXCEL_COLS) {
            throw new ExcelException("列号超出 Excel 上限（A-XFD）: " + text);
        }
    }

    /** 0-based 列号 → Excel 列字母（A、B、...、AA） */
    public static String columnLetter(int col) {
        StringBuilder sb = new StringBuilder();
        int n = col + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.append((char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.reverse().toString();
    }

    /** Excel 列字母 → 0-based 列号 */
    public static int columnIndex(String letters) {
        int n = 0;
        for (int i = 0; i < letters.length(); i++) {
            char c = Character.toUpperCase(letters.charAt(i));
            n = n * 26 + (c - 'A' + 1);
        }
        return n - 1;
    }

    /** 0-based 行列 → A1 绝对地址（不带 $） */
    public static String cellRef(int row, int col) {
        return columnLetter(col) + (row + 1);
    }

    /** 工作表名清单（按工作簿顺序，用于错误提示） */
    public static List<String> sheetNames(Workbook wb) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < wb.getNumberOfSheets(); i++) out.add(wb.getSheetName(i));
        return out;
    }

    public static String sheetNamesText(Workbook wb) {
        List<String> names = sheetNames(wb);
        if (names.size() <= 20) return join(names, "、");
        return join(names.subList(0, 20), "、") + "…（共 " + names.size() + " 个）";
    }

    /**
     * 选择工作表：先按名称精确匹配，再忽略大小写；纯数字在无同名工作表时按 1-based 序号解析。
     * 缺省第一个工作表。
     */
    public static Sheet selectSheet(Workbook wb, String arg) throws ExcelException {
        int count = wb.getNumberOfSheets();
        if (count == 0) throw new ExcelException("工作簿没有工作表");
        if (arg == null || arg.trim().isEmpty()) return wb.getSheetAt(0);
        String s = arg.trim();
        Sheet byName = wb.getSheet(s);
        if (byName != null) return byName;
        for (int i = 0; i < count; i++) {
            String n = wb.getSheetName(i);
            if (n != null && n.equalsIgnoreCase(s)) return wb.getSheetAt(i);
        }
        if (s.matches("[0-9]{1,6}")) {
            int idx = Integer.parseInt(s);
            if (idx >= 1 && idx <= count) return wb.getSheetAt(idx - 1);
        }
        throw new ExcelException("工作表不存在: " + s + "（可用: " + sheetNamesText(wb) + "）");
    }

    /** 工作表序号（1-based，用于元信息展示）；找不到返回 -1 */
    public static int sheetNumber(Workbook wb, Sheet sheet) {
        return wb.getSheetIndex(sheet) + 1;
    }

    /** 校验工作表名（Excel 名称限制）；跨工作表重名由调用方另行检查 */
    public static void validateSheetName(String name) throws ExcelException {
        if (name == null || name.trim().isEmpty()) throw new ExcelException("工作表名不能为空");
        String s = name.trim();
        if (s.length() > 31) throw new ExcelException("工作表名不能超过 31 个字符: " + s);
        String bad = "[]:*?/\\";
        for (int i = 0; i < bad.length(); i++) {
            if (s.indexOf(bad.charAt(i)) >= 0) {
                throw new ExcelException("工作表名不能包含 " + bad.charAt(i) + ": " + s);
            }
        }
        if (s.startsWith("'") || s.endsWith("'")) {
            throw new ExcelException("工作表名不能以单引号开头或结尾: " + s);
        }
    }

    /** 扩展名（小写，含点）；无扩展名返回 "" */
    public static String extension(Path p) {
        if (p == null || p.getFileName() == null) return "";
        String n = p.getFileName().toString();
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i).toLowerCase(Locale.ROOT);
    }

    /** 读取格式校验：xlsx/xls/xlsm */
    public static void checkReadableExtension(Path p) throws ExcelException {
        String ext = extension(p);
        if (!".xlsx".equals(ext) && !".xls".equals(ext) && !".xlsm".equals(ext)) {
            throw new ExcelException("仅支持读取 .xlsx / .xls / .xlsm 文件: " + p);
        }
    }

    /** 新建/覆盖只写 xlsx（不写 xlsm，避免宏丢失） */
    public static void checkWritableExtension(Path p) throws ExcelException {
        if (!".xlsx".equals(extension(p))) {
            throw new ExcelException("写入仅支持 .xlsx 文件（不写 .xls / .xlsm，避免格式降级或宏丢失）: " + p);
        }
    }

    /** 就地编辑：xlsx/xls；xlsm 拒绝（会丢 VBA 宏） */
    public static void checkEditableExtension(Path p) throws ExcelException {
        String ext = extension(p);
        if (".xlsm".equals(ext)) {
            throw new ExcelException("不支持修改 .xlsm（保存会丢失 VBA 宏）；请另存为 .xlsx 后再编辑: " + p);
        }
        if (!".xlsx".equals(ext) && !".xls".equals(ext)) {
            throw new ExcelException("仅支持修改 .xlsx / .xls 文件: " + p);
        }
    }

    /** 编辑后要按原格式写回：内容格式（HSSF/XSSF）与扩展名不一致时拒绝，防止写出扩展名错配的文件 */
    public static void checkWorkbookFormat(Workbook wb, Path p) throws ExcelException {
        String ext = extension(p);
        if (".xls".equals(ext) && wb instanceof org.apache.poi.xssf.usermodel.XSSFWorkbook) {
            throw new ExcelException("文件内容实际是 .xlsx，但扩展名为 .xls；请先改名或另存为 .xlsx 再编辑: " + p);
        }
        if (".xlsx".equals(ext) && wb instanceof org.apache.poi.hssf.usermodel.HSSFWorkbook) {
            throw new ExcelException("文件内容实际是 .xls，但扩展名为 .xlsx；请先改名或另存为 .xls 再编辑: " + p);
        }
    }

    /**
     * 打开工作簿；readOnly=true 走 XSSF read-only（大文件省内存）。
     * 编辑模式先整读进内存再解析：HSSF 直接持有文件句柄时 Windows 无法用临时文件原子覆盖目标。
     */
    public static Workbook open(Path p, boolean readOnly) throws ExcelException {
        try {
            if (readOnly) return WorkbookFactory.create(p.toFile(), null, true);
            long size = Files.size(p);
            if (size > MAX_EDIT_FILE_BYTES) {
                throw new ExcelException("文件过大，无法就地编辑（" + size + " 字节，上限 "
                        + MAX_EDIT_FILE_BYTES + " 字节）: " + p);
            }
            return WorkbookFactory.create(new ByteArrayInputStream(Files.readAllBytes(p)));
        } catch (EncryptedDocumentException e) {
            throw new ExcelException("文件已加密，无法读取: " + p);
        } catch (IOException e) {
            String msg = firstLine(e.getMessage());
            if (msg.contains("unsupported file type") || msg.contains("Can't open workbook")) {
                throw new ExcelException("不是有效的 Excel 文件（或格式已损坏）: " + p);
            }
            throw new ExcelException("无法读取 Excel 文件: " + msg);
        } catch (RuntimeException e) {
            throw new ExcelException("不是有效的 Excel 文件（或格式已损坏）: " + firstLine(e.getMessage()));
        }
    }

    /**
     * 原子保存：同目录临时文件写完后 REPLACE_EXISTING 覆盖目标。
     * 失败时删除临时文件，原文件不受影响（除非 move 阶段已部分完成，Windows 上为原子替换）。
     */
    public static void save(Workbook wb, Path target) throws ExcelException {
        Path abs = target.toAbsolutePath();
        Path parent = abs.getParent();
        Path tmp = null;
        try {
            if (parent != null) Files.createDirectories(parent);
            tmp = Files.createTempFile(parent == null ? target.getFileSystem().getPath(".") : parent,
                    ".minion-excel-", ".tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                wb.write(out);
            }
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                // Windows 上“已存在的目标 + ATOMIC_MOVE + REPLACE_EXISTING”常抛 AccessDenied/FileSystemException；
                // 退化为普通覆盖（同目录 rename 仍是原子替换语义；目标被占用时在此报错）
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (IOException e) {
            throw new ExcelException("保存 Excel 文件失败（文件可能正被 Excel 打开）: "
                    + firstLine(e.getMessage()));
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) { }
            }
        }
    }

    public static boolean isDate1904(Workbook wb) {
        return wb instanceof Date1904Support && ((Date1904Support) wb).isDate1904();
    }

    /**
     * 单元格 → 展示文本：公式默认读缓存结果（formulas=true 显示公式文本）；
     * 数字按单元格格式（日期/百分比/货币）渲染，General 用 BigDecimal 避免 1.0/科学计数法。
     */
    public static String cellText(Cell cell, boolean formulas, DataFormatter formatter, boolean date1904) {
        if (cell == null) return "";
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            if (formulas) return "=" + cell.getCellFormula();
            CellType cached;
            try {
                cached = cell.getCachedFormulaResultType();
            } catch (RuntimeException e) {
                return "";
            }
            switch (cached) {
                case NUMERIC:
                    return numberText(cell.getNumericCellValue(), cell.getCellStyle(), formatter, date1904);
                case STRING:
                    return safeString(cell);
                case BOOLEAN:
                    return cell.getBooleanCellValue() ? "TRUE" : "FALSE";
                case ERROR:
                    return errorText(cell);
                default:
                    return "";
            }
        }
        switch (type) {
            case NUMERIC:
                return numberText(cell.getNumericCellValue(), cell.getCellStyle(), formatter, date1904);
            case STRING:
                return safeString(cell);
            case BOOLEAN:
                return cell.getBooleanCellValue() ? "TRUE" : "FALSE";
            case ERROR:
                return errorText(cell);
            default:
                return "";
        }
    }

    private static String safeString(Cell cell) {
        try {
            String s = cell.getStringCellValue();
            return s == null ? "" : s;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String errorText(Cell cell) {
        try {
            return FormulaError.forInt(cell.getErrorCellValue()).getString();
        } catch (RuntimeException e) {
            return "#ERROR";
        }
    }

    /** 数字格式化：非 General 交给 DataFormatter（日期/百分比/货币），General 用原值防精度显示损失 */
    public static String numberText(double value, CellStyle style, DataFormatter formatter, boolean date1904) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return String.valueOf(value);
        String fmt = null;
        try {
            fmt = style == null ? null : style.getDataFormatString();
        } catch (RuntimeException ignored) { }
        if (fmt == null || "General".equalsIgnoreCase(fmt.trim()) || "@".equals(fmt)) {
            return plainNumber(value);
        }
        try {
            String s = formatter.formatRawCellContents(value, style.getIndex(), fmt, date1904);
            return s == null ? "" : s;
        } catch (RuntimeException e) {
            return plainNumber(value);
        }
    }

    /** General 数字：整数去掉 .0；小数用 BigDecimal 原生展开（避免科学计数法） */
    public static String plainNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return String.valueOf(value);
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        BigDecimal bd = BigDecimal.valueOf(value).stripTrailingZeros();
        String s = bd.toPlainString();
        return s.length() > 1000 ? bd.toString() : s;
    }

    /** 文件不存在/读取失败等异常的首行摘要（错误文案保持单行可读） */
    public static String firstLine(String message) {
        if (message == null || message.trim().isEmpty()) return "未知错误";
        String s = message.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    /** 估算列宽（CJK 按 2 个字符宽），上限 60；用于生成文件的 autoWidth */
    public static int displayWidth(String text) {
        if (text == null) return 0;
        int width = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            width += isWide(cp) ? 2 : 1;
            i += Character.charCount(cp);
        }
        return Math.min(width, 60);
    }

    private static boolean isWide(int cp) {
        return (cp >= 0x1100 && cp <= 0x115F)
                || (cp >= 0x2E80 && cp <= 0xA4CF)
                || (cp >= 0xAC00 && cp <= 0xD7A3)
                || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0xFE30 && cp <= 0xFE4F)
                || (cp >= 0xFF00 && cp <= 0xFF60)
                || (cp >= 0xFFE0 && cp <= 0xFFE6)
                || (cp >= 0x1F300 && cp <= 0x1FAFF)
                || (cp >= 0x20000 && cp <= 0x3FFFD);
    }

    /** 最后一个有内容的行（0-based）；空表返回 -1。逐行向下找，防末尾空样式行导致追加位置后移。 */
    public static int lastDataRow(Sheet sheet) {
        int last = sheet.getLastRowNum();
        for (int r = last; r >= 0; r--) {
            if (rowHasContent(sheet.getRow(r))) return r;
        }
        return -1;
    }

    /**
     * 第一个有内容的行（0-based）：跳过顶部只有格式/空样式的行。最多扫 maxScan 行，
     * 扫不到时退回工作表首行（避免有百万空样式行的怪文件把读取拖死）。
     */
    public static int firstDataRow(Sheet sheet, int maxScan) {
        int last = sheet.getLastRowNum();
        if (last < 0) return -1;
        int end = (int) Math.min((long) last, Math.max(0, maxScan));
        for (int r = 0; r <= end; r++) {
            if (rowHasContent(sheet.getRow(r))) return r;
        }
        int fallback = sheet.getFirstRowNum();
        return Math.max(0, fallback);
    }

    private static boolean rowHasContent(Row row) {
        if (row == null) return false;
        short first = row.getFirstCellNum();
        short end = row.getLastCellNum();
        if (first < 0 || end < 0) return false;
        for (int c = first; c < end; c++) {
            Cell cell = row.getCell(c);
            if (cell != null && cell.getCellType() != CellType.BLANK) return true;
        }
        return false;
    }

    public static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
