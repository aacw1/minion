package com.minion.core.tools.docx;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBody;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Word 工具纯函数/IO 支撑：扩展名与大小校验、XWPF 打开/原子保存、
 * 文本清洗、Markdown 单元格转义、A4 页面设置等。
 */
public final class DocxSupport {

    /** 读取文件大小上限 */
    public static final long MAX_READ_FILE_BYTES = 30L * 1024 * 1024;
    /** 就地编辑文件大小上限（需整读进内存，避免 Windows 文件句柄锁） */
    public static final long MAX_EDIT_FILE_BYTES = 50L * 1024 * 1024;
    /** 写入 Markdown 字符上限 */
    public static final int MAX_MARKDOWN_CHARS = 200000;
    /** 写入块数上限（段落/表格/列表项等） */
    public static final int MAX_BLOCKS = 20000;
    /** 单次输出字符上限（同时低于 ToolOutputGate 的 30000） */
    public static final int MAX_OUTPUT_CHARS = 30000;
    /** 读取正文段落上限 */
    public static final int MAX_PARAGRAPHS = 5000;
    /** 读取表格行列上限 */
    public static final int MAX_TABLE_ROWS = 200;
    public static final int MAX_TABLE_COLS = 50;
    /** 读取单元格截断字符 */
    public static final int READ_CELL_MAX = 300;
    /** 写入单元格/run 文本硬上限（Word 单元格上限 32767） */
    public static final int MAX_CELL_TEXT = 32767;
    /** 单 run 文本分片上限（避免超长 run 触发兼容问题） */
    public static final int MAX_RUN_TEXT = 30000;
    /** 替换操作条数上限 */
    public static final int MAX_REPLACE_OPERATIONS = 1000;
    /** 单次编辑命中替换数量上限 */
    public static final int MAX_REPLACE_HITS = 5000;

    private DocxSupport() { }

    /** 扩展名（小写，含点）；无扩展名返回 "" */
    public static String extension(Path p) {
        if (p == null || p.getFileName() == null) return "";
        String n = p.getFileName().toString();
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i).toLowerCase(Locale.ROOT);
    }

    public static void checkReadableExtension(Path p) throws DocxException {
        String ext = extension(p);
        if (".docx".equals(ext)) return;
        if (".doc".equals(ext)) {
            throw new DocxException("不支持旧版 .doc 格式，请先用 Word 另存为 .docx: " + p);
        }
        if (".docm".equals(ext)) {
            throw new DocxException("不支持含宏的 .docm 格式（保存会丢失宏），请另存为 .docx: " + p);
        }
        throw new DocxException("仅支持 .docx 文件: " + p);
    }

    public static void checkWritableExtension(Path p) throws DocxException {
        String ext = extension(p);
        if (".docx".equals(ext)) return;
        if (".doc".equals(ext)) {
            throw new DocxException("写入仅支持 .docx 文件（不写旧版 .doc）: " + p);
        }
        if (".docm".equals(ext)) {
            throw new DocxException("写入仅支持 .docx 文件（不写 .docm，避免丢宏）: " + p);
        }
        throw new DocxException("仅支持写入 .docx 文件: " + p);
    }

    public static void checkEditableExtension(Path p) throws DocxException {
        String ext = extension(p);
        if (".docx".equals(ext)) return;
        if (".docm".equals(ext)) {
            throw new DocxException("不支持修改 .docm（保存会丢失 VBA 宏）；请另存为 .docx 后再编辑: " + p);
        }
        if (".doc".equals(ext)) {
            throw new DocxException("不支持修改旧版 .doc；请另存为 .docx 后再编辑: " + p);
        }
        throw new DocxException("仅支持修改 .docx 文件: " + p);
    }

    /**
     * 打开 .docx：先整读进内存再用 ByteArrayInputStream 解析，解析后不持有目标文件句柄，
     * 避免 Windows 下 Word/WPS 占用时无法原子覆盖。
     */
    public static XWPFDocument open(Path p, boolean edit) throws DocxException {
        long limit = edit ? MAX_EDIT_FILE_BYTES : MAX_READ_FILE_BYTES;
        long size;
        try {
            size = Files.size(p);
        } catch (IOException e) {
            throw new DocxException("无法读取文件属性: " + firstLine(e.getMessage()));
        }
        if (size > limit) {
            throw new DocxException((edit ? "文件过大，无法就地编辑" : "文件过大，无法读取")
                    + "（" + size + " 字节，上限 " + limit + " 字节）: " + p);
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(p);
        } catch (IOException e) {
            throw new DocxException("无法读取 Word 文件: " + firstLine(e.getMessage()));
        }
        try {
            return new XWPFDocument(new ByteArrayInputStream(bytes));
        } catch (RuntimeException e) {
            throw classifyOpenError(e, p);
        } catch (IOException e) {
            throw classifyOpenError(e, p);
        }
    }

    private static DocxException classifyOpenError(Exception e, Path p) {
        String msg = firstLine(e.getMessage());
        String lower = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        if (lower.contains("encrypt") || lower.contains("password") || lower.contains("加密")) {
            return new DocxException("文件已加密，无法读取: " + p);
        }
        if (lower.contains("ole2") || lower.contains("not office xml")
                || lower.contains("unsupported file type")
                || lower.contains("not a valid office open xml")) {
            return new DocxException("不是有效的 .docx（可能是旧版 .doc 或已损坏）: " + p
                    + (msg.isEmpty() ? "" : "；" + msg));
        }
        return new DocxException("不是有效的 .docx 文件（或格式已损坏）: " + p
                + (msg.isEmpty() ? "" : "；" + msg));
    }

    /**
     * 原子保存：同目录临时文件写完后 REPLACE_EXISTING 覆盖目标。
     * 失败时删除临时文件，原文件不受影响。
     */
    public static void save(XWPFDocument doc, Path target) throws DocxException {
        Path abs = target.toAbsolutePath();
        Path parent = abs.getParent();
        Path tmp = null;
        try {
            if (parent != null) Files.createDirectories(parent);
            Path tmpDir = parent == null ? abs.getFileSystem().getPath(".") : parent;
            tmp = Files.createTempFile(tmpDir, ".minion-docx-", ".tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                doc.write(out);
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
            throw new DocxException("保存 Word 文件失败（文件可能正被 Word 打开）: "
                    + firstLine(e.getMessage()));
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) { }
            }
        }
    }

    /** A4 页面 + 2.54cm 页边距（仅新建文档调用；追加/编辑不改变原页面设置） */
    public static void applyA4Page(XWPFDocument doc) {
        try {
            CTBody body = doc.getDocument().getBody();
            CTSectPr sectPr = body.isSetSectPr() ? body.getSectPr() : body.addNewSectPr();
            CTPageSz size = sectPr.isSetPgSz() ? sectPr.getPgSz() : sectPr.addNewPgSz();
            size.setW(BigInteger.valueOf(11906));
            size.setH(BigInteger.valueOf(16838));
            CTPageMar margin = sectPr.isSetPgMar() ? sectPr.getPgMar() : sectPr.addNewPgMar();
            margin.setTop(BigInteger.valueOf(1440));
            margin.setBottom(BigInteger.valueOf(1440));
            margin.setLeft(BigInteger.valueOf(1440));
            margin.setRight(BigInteger.valueOf(1440));
        } catch (RuntimeException ignored) {
            // 页面设置失败不阻断内容生成（Word 会使用默认页面）
        }
    }

    /**
     * 文本安全清洗：统一换行、去掉 XML 1.0 不允许的控制字符、孤立代理项替换为 '?'。
     * 不处理制表符（由写入层转成 Word tab）。
     */
    public static String sanitizeText(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                // CRLF / 单独 CR 都归一为一个 LF
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                sb.append('\n');
                continue;
            }
            if (c == '\n' || c == '\t') {
                sb.append(c);
                continue;
            }
            if (c < 0x20 || c == 0x7F) continue;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(i + 1));
                    i++;
                } else {
                    sb.append('?');
                }
            } else if (Character.isLowSurrogate(c)) {
                sb.append('?');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Markdown 表格单元格：转义竖线、换行转 &lt;br&gt;、超长截断；空单元输出单空格 */
    public static String markdownCell(String text, int max) {
        String t = text == null ? "" : text;
        t = t.replace("\r\n", "\n").replace('\r', '\n');
        if (max > 0 && t.length() > max) {
            t = t.substring(0, max) + "…[共 " + text.length() + " 字符]";
        }
        t = t.replace("|", "\\|").replace("\n", "<br>");
        return t.isEmpty() ? " " : t;
    }

    /** 段落文本转 Markdown 行：制表符转 4 空格、换行转硬换行 */
    public static String markdownParagraph(String text) {
        if (text == null) return "";
        String t = text.replace("\r\n", "\n").replace('\r', '\n');
        t = t.replace("\t", "    ");
        t = t.replace("\n", "  \n");
        return t;
    }

    /** 异常消息首行摘要（错误文案保持单行可读） */
    public static String firstLine(String message) {
        if (message == null || message.trim().isEmpty()) return "未知错误";
        String s = message.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
