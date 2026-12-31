package com.minion.core.tools.docx;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.ToolContext;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;

import static org.junit.Assert.*;

/** Word 三工具往返：Markdown 写入/读取/修改、列表/表格/格式、路径守卫与安全限制 */
public class DocxToolTest {

    private Path dir;
    private ToolContext ctx;
    private DocxWriteTool write;
    private DocxReadTool read;
    private DocxEditTool edit;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("docx-tool-test");
        Workspace ws = new Workspace(dir.toString());
        ctx = new ToolContext(ws, dir.resolve(".tmp").toString());
        write = new DocxWriteTool(ctx);
        read = new DocxReadTool(ctx);
        edit = new DocxEditTool(ctx);
    }

    @After
    public void tearDown() throws Exception {
        if (dir == null || !Files.exists(dir)) return;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws java.io.IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, java.io.IOException exc) throws java.io.IOException {
                Files.deleteIfExists(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static JsonObject writeArgs(String path, String markdown) {
        JsonObject a = new JsonObject();
        a.addProperty("path", path);
        a.addProperty("markdown", markdown);
        return a;
    }

    private static JsonObject readArgs(String path) {
        JsonObject a = new JsonObject();
        a.addProperty("path", path);
        return a;
    }

    private static JsonObject replaceSpec(String find, String replacement) {
        JsonObject o = new JsonObject();
        o.addProperty("find", find);
        o.addProperty("replace", replacement);
        return o;
    }

    private static JsonObject tableCell(int table, int row, int col, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("table", table);
        o.addProperty("row", row);
        o.addProperty("col", col);
        o.addProperty("text", text);
        return o;
    }

    @Test
    public void writeReadRoundTripWithStructure() {
        String md = "# 一级标题\n\n"
                + "这是正文，包含 **粗体**、*斜体*、~~删除线~~ 和 `code`。\n\n"
                + "## 数据\n\n"
                + "- 甲\n- 乙\n  - 乙一\n\n"
                + "1. 第一\n2. 第二\n\n"
                + "| 名称 | 数量 |\n|---|---|\n| 苹果 | 3 |\n| 香蕉 | 5 |\n\n"
                + "> 引用文字\n\n"
                + "```java\nint a = 1;\n```\n\n"
                + "---\n\n末尾段落。\n";
        JsonObject wa = writeArgs("report.docx", md);
        wa.addProperty("title", "报告标题");
        ToolResult w = write.execute(wa);
        assertTrue(w.output, w.ok);
        assertTrue(w.output.contains("report.docx"));
        assertTrue(w.output.contains("1 个表格"));

        ToolResult r = read.execute(readArgs("report.docx"));
        assertTrue(r.output, r.ok);
        assertTrue("标题", r.output.contains("# 报告标题"));
        assertTrue("一级标题", r.output.contains("# 一级标题"));
        assertTrue("二级标题", r.output.contains("## 数据"));
        assertTrue("段落", r.output.contains("这是正文，包含 粗体、斜体、删除线 和 code。"));
        assertTrue("无序列表", r.output.contains("- 甲") && r.output.contains("- 乙"));
        assertTrue("嵌套列表缩进", r.output.contains("  - 乙一"));
        assertTrue("有序列表", r.output.contains("1. 第一") && r.output.contains("2. 第二"));
        assertTrue("表格", r.output.contains("| 名称 | 数量 |"));
        assertTrue("表格数据", r.output.contains("| 苹果 | 3 |"));
        assertTrue("引用", r.output.contains("引用文字"));
        assertTrue("代码块", r.output.contains("int a = 1;"));
        assertTrue("末尾", r.output.contains("末尾段落。"));

        XWPFDocument doc = null;
        try {
            doc = DocxSupport.open(dir.resolve("report.docx"), false);
            assertNotNull("生成文档应有编号定义", doc.getNumbering());
            assertEquals(1, doc.getTables().size());
            XWPFParagraph title = doc.getParagraphs().get(0);
            assertNotNull("标题应带 outlineLvl", title.getCTP().getPPr().getOutlineLvl());
            assertEquals("11906", String.valueOf(
                    doc.getDocument().getBody().getSectPr().getPgSz().getW()));
        } catch (Exception e) {
            fail("生成文档结构校验失败: " + e);
        } finally {
            if (doc != null) {
                try { doc.close(); } catch (Exception ignored) { }
            }
        }
    }

    @Test
    public void writeOverwriteReplacesContent() {
        assertTrue(write.execute(writeArgs("a.docx", "旧内容")).ok);
        ToolResult second = write.execute(writeArgs("a.docx", "新内容"));
        assertTrue(second.output, second.ok);
        assertTrue(second.output.contains("覆盖"));

        ToolResult r = read.execute(readArgs("a.docx"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("新内容"));
        assertFalse(r.output.contains("旧内容"));
    }

    @Test
    public void writeAndReadRejectLegacyAndMacroFormats() throws Exception {
        assertFalse(write.execute(writeArgs("a.doc", "x")).ok);
        assertFalse(write.execute(writeArgs("a.docm", "x")).ok);

        Path doc = dir.resolve("a.doc");
        Files.write(doc, new byte[]{1, 2, 3});
        ToolResult r = read.execute(readArgs("a.doc"));
        assertFalse(r.ok);
        assertTrue(r.output.contains(".doc"));

        Path docm = dir.resolve("a.docm");
        Files.write(docm, new byte[]{1, 2, 3});
        ToolResult e = edit.execute(writeArgs("a.docm", "x"));
        assertFalse(e.ok);
        assertTrue(e.output.contains(".docm"));
    }

    @Test
    public void editReplacesAppendsAndUpdatesTableCell() {
        String md = "# 文档\n\n旧内容一。\n\n旧内容二。\n\n"
                + "| 姓名 | 年龄 |\n|---|---|\n| 张三 | 30 |\n| 李四 | 25 |\n";
        assertTrue(write.execute(writeArgs("edit.docx", md)).ok);

        JsonObject args = new JsonObject();
        args.addProperty("path", "edit.docx");
        JsonArray replacements = new JsonArray();
        replacements.add(replaceSpec("旧内容", "新内容"));
        args.add("replace", replacements);
        JsonArray cells = new JsonArray();
        cells.add(tableCell(1, 2, 2, "31"));
        args.add("tableCells", cells);
        args.addProperty("appendMarkdown", "## 附录\n\n追加段落。\n");

        ToolResult e = edit.execute(args);
        assertTrue(e.output, e.ok);
        assertTrue(e.output.contains("替换 2 处"));
        assertTrue(e.output.contains("更新 1 个表格单元格"));
        assertTrue(e.output.contains("追加 Markdown"));

        ToolResult r = read.execute(readArgs("edit.docx"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output.contains("新内容一"));
        assertTrue(r.output.contains("新内容二"));
        assertFalse(r.output.contains("旧内容一"));
        assertTrue(r.output.contains("| 张三 | 31 |"));
        assertTrue("未修改单元格保留", r.output.contains("| 李四 | 25 |"));
        assertTrue(r.output.contains("## 附录"));
        assertTrue(r.output.contains("追加段落。"));
    }

    @Test
    public void editReplacesAcrossRunsAndKeepsOtherRuns() throws Exception {
        Path file = dir.resolve("runs.docx");
        XWPFDocument doc = new XWPFDocument();
        XWPFParagraph p = doc.createParagraph();
        p.createRun().setText("Hello ");
        p.createRun().setText("World");
        XWPFRun tail = p.createRun();
        tail.setText("!");
        DocxSupport.save(doc, file);
        doc.close();

        JsonObject args = new JsonObject();
        args.addProperty("path", "runs.docx");
        JsonArray replacements = new JsonArray();
        replacements.add(replaceSpec("Hello World", "Hi"));
        args.add("replace", replacements);
        ToolResult e = edit.execute(args);
        assertTrue(e.output, e.ok);
        assertTrue(e.output.contains("替换 1 处"));

        XWPFDocument after = DocxSupport.open(file, false);
        try {
            XWPFParagraph first = after.getParagraphs().get(0);
            assertEquals("Hi!", first.getText());
            assertEquals("Hi", first.getRuns().get(0).text());
            assertEquals("!", first.getRuns().get(2).text());
        } finally {
            after.close();
        }
    }

    @Test
    public void editAppendsListToExistingNumberedDocument() {
        assertTrue(write.execute(writeArgs("append-list.docx", "正文\n\n- 旧项目\n")).ok);

        JsonObject args = new JsonObject();
        args.addProperty("path", "append-list.docx");
        args.addProperty("appendMarkdown", "- 新项目\n\n1. 新编号\n2. 第二项\n");
        ToolResult e = edit.execute(args);
        assertTrue(e.output, e.ok);

        ToolResult r = read.execute(readArgs("append-list.docx"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output.contains("- 旧项目"));
        assertTrue(r.output.contains("- 新项目"));
        assertTrue(r.output.contains("1. 新编号"));
        assertTrue(r.output.contains("2. 第二项"));
    }

    @Test
    public void editRequiresAnOperationAndNonEmptyFind() {
        assertTrue(write.execute(writeArgs("noop.docx", "内容")).ok);

        JsonObject empty = new JsonObject();
        empty.addProperty("path", "noop.docx");
        ToolResult noOp = edit.execute(empty);
        assertFalse(noOp.ok);
        assertTrue(noOp.output.contains("没有可执行的修改"));

        JsonObject badFind = new JsonObject();
        badFind.addProperty("path", "noop.docx");
        JsonArray replacements = new JsonArray();
        replacements.add(replaceSpec("", "x"));
        badFind.add("replace", replacements);
        ToolResult bad = edit.execute(badFind);
        assertFalse(bad.ok);
        assertTrue(bad.output.contains("find 不能为空"));
    }

    @Test
    public void readMissingAndOutsideWriteAllowed() throws Exception {
        ToolResult missing = read.execute(readArgs("missing.docx"));
        assertFalse(missing.ok);
        assertTrue(missing.output.contains("文件不存在"));

        Path outsideDir = Files.createTempDirectory("docx-outside");
        Path outsideFile = outsideDir.resolve("outside.docx");
        try {
            String outside = outsideFile.toString();
            ToolResult w = write.execute(writeArgs(outside, "x"));
            assertTrue(w.output, w.ok);
            assertTrue(Files.exists(outsideFile));
        } finally {
            Files.deleteIfExists(outsideFile);
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    public void readIncludesHeaderFooterOnlyWhenRequested() throws Exception {
        Path file = dir.resolve("hf.docx");
        XWPFDocument doc = new XWPFDocument();
        doc.createParagraph().createRun().setText("正文内容");
        XWPFHeader header = doc.createHeader(HeaderFooterType.DEFAULT);
        header.createParagraph().createRun().setText("页眉文字");
        XWPFFooter footer = doc.createFooter(HeaderFooterType.DEFAULT);
        footer.createParagraph().createRun().setText("页脚文字");
        DocxSupport.save(doc, file);
        doc.close();

        ToolResult without = read.execute(readArgs("hf.docx"));
        assertTrue(without.ok);
        assertFalse(without.output.contains("页眉文字"));
        assertFalse(without.output.contains("页脚文字"));

        JsonObject withArgs = readArgs("hf.docx");
        withArgs.addProperty("includeHeaderFooter", true);
        ToolResult with = read.execute(withArgs);
        assertTrue(with.output, with.ok);
        assertTrue(with.output.contains("=== 页眉 ==="));
        assertTrue(with.output.contains("页眉文字"));
        assertTrue(with.output.contains("=== 页脚 ==="));
        assertTrue(with.output.contains("页脚文字"));
    }

    @Test
    public void readExternalOutlineHeadingAndTable() throws Exception {
        Path file = dir.resolve("external.docx");
        XWPFDocument doc = new XWPFDocument();
        XWPFParagraph h = doc.createParagraph();
        h.getCTP().addNewPPr().addNewOutlineLvl().setVal(BigInteger.valueOf(0));
        h.createRun().setText("外部标题");
        doc.createParagraph().createRun().setText("外部正文");
        XWPFTable t = doc.createTable(2, 2);
        XWPFTableRow head = t.getRow(0);
        head.getCell(0).setText("列A");
        head.getCell(1).setText("列B");
        XWPFTableRow body = t.getRow(1);
        body.getCell(0).setText("值1");
        body.getCell(1).setText("值2");
        DocxSupport.save(doc, file);
        doc.close();

        ToolResult r = read.execute(readArgs("external.docx"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output.contains("# 外部标题"));
        assertTrue(r.output.contains("外部正文"));
        assertTrue(r.output.contains("| 列A | 列B |"));
        assertTrue(r.output.contains("| 值1 | 值2 |"));
    }

    @Test
    public void readMaxCharsTruncatesAndRejectsInvalidValue() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append("第").append(i).append("段内容。\n\n");
        assertTrue(write.execute(writeArgs("long.docx", sb.toString())).ok);

        JsonObject args = readArgs("long.docx");
        args.addProperty("maxChars", 1000);
        ToolResult r = read.execute(args);
        assertTrue(r.output, r.ok);
        assertTrue("输出不应超过 maxChars: " + r.output.length(), r.output.length() <= 1000);
        assertTrue(r.output.contains("已截断"));

        JsonObject bad = readArgs("long.docx");
        bad.addProperty("maxChars", 500);
        ToolResult b = read.execute(bad);
        assertFalse(b.ok);
        assertTrue(b.output.contains("1000-50000"));
    }

    @Test
    public void writeRejectsTooLargeMarkdown() {
        char[] chars = new char[DocxSupport.MAX_MARKDOWN_CHARS + 1];
        java.util.Arrays.fill(chars, 'a');
        ToolResult r = write.execute(writeArgs("big.docx", new String(chars)));
        assertFalse(r.ok);
        assertTrue(r.output.contains("Markdown 内容过长"));
    }

    @Test
    public void writePageBreakMarker() throws Exception {
        assertTrue(write.execute(writeArgs("pagebreak.docx",
                "第一页\n\n<!-- pagebreak -->\n\n第二页\n")).ok);
        XWPFDocument doc = DocxSupport.open(dir.resolve("pagebreak.docx"), false);
        try {
            String xml = doc.getDocument().xmlText();
            assertTrue("应写入分页符: " + xml,
                    xml.contains("w:br") && (xml.contains("w:type=\"page\"")
                            || xml.contains("w:type='page'")));
        } finally {
            doc.close();
        }
    }

    @Test
    public void writeAppliesA4AndFirstLineIndent() throws Exception {
        JsonObject args = writeArgs("format.docx", "正文第一段。\n\n正文第二段。\n");
        args.addProperty("title", "标题");
        assertTrue(write.execute(args).ok);

        XWPFDocument doc = DocxSupport.open(dir.resolve("format.docx"), false);
        try {
            assertEquals("11906", String.valueOf(
                    doc.getDocument().getBody().getSectPr().getPgSz().getW()));
            assertEquals("16838", String.valueOf(
                    doc.getDocument().getBody().getSectPr().getPgSz().getH()));
            XWPFParagraph body = doc.getParagraphs().get(1);
            assertEquals(440, body.getIndentationFirstLine());
        } finally {
            doc.close();
        }
    }

    @Test
    public void corruptDocxReportsReadableError() throws Exception {
        Files.write(dir.resolve("bad.docx"), "not a zip".getBytes(StandardCharsets.UTF_8));
        ToolResult r = read.execute(readArgs("bad.docx"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("不是有效的 .docx"));
    }

    /** path 字段保留必填与路径类型；相对路径基准由系统提示词统一说明，不在每个字段重复 */
    @Test
    public void pathSchemaSaysRequiredAndAbsolute() {
        for (DocxTool t : new DocxTool[]{read, write, edit}) {
            String d = t.schema().getAsJsonObject("properties").getAsJsonObject("path")
                    .get("description").getAsString();
            assertTrue(t.name() + ": " + d, d.contains("必填"));
            assertTrue(t.name() + ": " + d, d.contains("绝对路径"));
            assertFalse(t.name() + " 不应逐字段重复会话当前目录口径: " + d, d.contains("会话当前目录"));
            assertFalse(t.name() + " 描述不应再用 cwd 缩写", t.description().contains("cwd"));
        }
    }

    /** 顶层描述只留用途；Markdown 语法/上限与编辑细则必须已迁到字段说明里 */
    @Test
    public void schemaCarriesDetailsMovedOutOfTopLevelDescription() {
        assertTrue("DocxWrite 顶层描述应精简", write.description().length() < 120);
        JsonObject writeProps = write.schema().getAsJsonObject("properties");
        String md = writeProps.getAsJsonObject("markdown").get("description").getAsString();
        assertTrue(md, md.contains("pagebreak") && md.contains("上限"));
        JsonObject editProps = edit.schema().getAsJsonObject("properties");
        String replaceDesc = editProps.getAsJsonObject("replace").get("description").getAsString();
        assertTrue(replaceDesc, replaceDesc.contains("跨 run"));
        String cellsDesc = editProps.getAsJsonObject("tableCells").get("description").getAsString();
        assertTrue(cellsDesc, cellsDesc.contains("顶层表格"));
    }
}
