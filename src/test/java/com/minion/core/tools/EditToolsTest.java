package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class EditToolsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Workspace ws;
    private WriteTool write;
    private EditTool edit;

    @org.junit.Before
    public void setup() throws Exception {
        ws = new Workspace(tmp.newFolder("work").getAbsolutePath());
        write = new WriteTool(ws);
        edit = new EditTool(ws);
    }

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }
    private Path p(String rel) { return Paths.get(ws.workDir(), rel); }

    @Test
    public void write_newFile_andOverwrite_success() throws Exception {
        ToolResult r = write.execute(args("{\"path\":\"new.txt\",\"content\":\"hello\"}"));
        assertTrue(r.output, r.ok);
        assertEquals("hello", new String(Files.readAllBytes(p("new.txt")), StandardCharsets.UTF_8));

        ToolResult r2 = write.execute(args("{\"path\":\"new.txt\",\"content\":\"new\"}"));
        assertTrue(r2.output, r2.ok);
        assertEquals("new", new String(Files.readAllBytes(p("new.txt")), StandardCharsets.UTF_8));
    }

    @Test
    public void write_outsideWorkspace_success() throws Exception {
        Path outside = tmp.newFolder("outside").toPath().resolve("nested").resolve("out.txt");
        ToolResult r = write.execute(args("{\"path\":\"" + outside.toString().replace("\\", "\\\\")
                + "\",\"content\":\"x\"}"));
        assertTrue(r.output, r.ok);
        assertEquals("x", new String(Files.readAllBytes(outside), StandardCharsets.UTF_8));
    }

    @Test
    public void edit_outsideWorkspace_success() throws Exception {
        Path outside = tmp.newFolder("outside-edit").toPath().resolve("a.txt");
        Files.write(outside, "abc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"" + outside.toString().replace("\\", "\\\\")
                + "\",\"oldString\":\"abc\",\"newString\":\"xyz\"}"));
        assertTrue(r.output, r.ok);
        assertEquals("xyz", new String(Files.readAllBytes(outside), StandardCharsets.UTF_8));
    }

    @Test
    public void edit_replace_matches() throws Exception {
        Files.write(p("b.txt"), "int x = 1;\nint y = 2;".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"int x = 1;\",\"newString\":\"int x = 100;\"}"));
        assertTrue(r.ok);
        String content = new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8);
        assertTrue(content.contains("int x = 100;"));
        assertFalse(content.contains("int x = 1;"));
    }

    @Test
    public void edit_crlfFile_matchesLfOldString() throws Exception {
        Files.write(p("b.txt"), "int x = 1;\r\nint y = 2;".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"int x = 1;\",\"newString\":\"int x = 100;\"}"));
        assertTrue(r.ok);
        String content = new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8);
        assertTrue("写回应保持 CRLF", content.contains("int x = 100;\r\nint y = 2;"));
    }

    @Test
    public void edit_crlfFile_matchesMultiLineLfOldString() throws Exception {
        Files.write(p("b.txt"), "a\r\nb\r\nc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"a\\nb\",\"newString\":\"A\\nB\"}"));
        assertTrue(r.output, r.ok);
        String content = new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8);
        assertTrue("多行替换后仍保持 CRLF", content.contains("A\r\nB\r\nc"));
    }

    /** GBK 编码文件（记事本 ANSI 保存）：编辑成功且写回仍为 GBK，不得重编码破坏其余内容 */
    @Test
    public void edit_gbkFile_editsAndPreservesEncoding() throws Exception {
        Files.write(p("b.txt"), "阿诗丹顿".getBytes(Charset.forName("GBK")));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"阿诗丹顿\",\"newString\":\"阿诗丹顿2\"}"));
        assertTrue(r.output, r.ok);
        String gbkDecoded = new String(Files.readAllBytes(p("b.txt")), Charset.forName("GBK"));
        assertEquals("写回应保持 GBK 编码（若被重编码为 UTF-8，GBK 解码是乱码）", "阿诗丹顿2", gbkDecoded);
    }

    @Test
    public void edit_noMatch_returnsErrorWithoutRequiringRead() throws Exception {
        Files.write(p("b.txt"), "abc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"zzz\",\"newString\":\"x\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("未找到"));
        assertTrue("错误信息应指向 oldString 匹配检查", r.output.contains("oldString"));
    }

    @Test
    public void edit_multiMatch_requiresReplaceAll() throws Exception {
        Files.write(p("b.txt"), "x=1\nx=2".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"x=\",\"newString\":\"y=\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("多处匹配"));
        ToolResult r2 = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"x=\",\"newString\":\"y=\",\"replaceAll\":true}"));
        assertTrue(r2.ok);
        assertTrue(new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8).contains("y="));
    }

    @Test
    public void edit_emptyOldString_error() throws Exception {
        Files.write(p("b.txt"), "abc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"\",\"newString\":\"x\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("不能为空"));
    }

    @Test
    public void write_toDirectory_error() throws Exception {
        Files.createDirectories(p("adir"));
        ToolResult r = write.execute(args("{\"path\":\"adir\",\"content\":\"x\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("是目录"));
    }

    @Test
    public void writeAndEdit_schemaAndDescriptionsExposeUsageBoundaries() {
        JsonObject wprops = write.schema().getAsJsonObject("properties");
        assertEquals("string", wprops.getAsJsonObject("path").get("type").getAsString());
        assertEquals("string", wprops.getAsJsonObject("content").get("type").getAsString());
        assertTrue(wprops.getAsJsonObject("path").has("description"));
        assertTrue(wprops.getAsJsonObject("content").has("description"));
        assertTrue(write.description().contains("UTF-8"));
        assertFalse("确认提示应移除", write.description().contains("确认"));
        assertTrue("应引导局部修改使用 Edit", write.description().contains("Edit"));

        JsonObject eprops = edit.schema().getAsJsonObject("properties");
        assertEquals("boolean", eprops.getAsJsonObject("replaceAll").get("type").getAsString());
        for (String name : new String[]{"path", "oldString", "newString", "replaceAll"}) {
            assertTrue(name + " 必须有字段说明", eprops.getAsJsonObject(name).has("description"));
        }
        assertTrue(edit.description().contains("非正则"));
        assertTrue(edit.description().contains("唯一匹配"));
        assertTrue(edit.description().contains("replaceAll=true"));
        assertTrue(edit.description().contains("空串"));
    }

    /** Edit 必须把三个必填参数名说在顶层描述/schema 描述/字段说明里，并明确 path 可用绝对路径 */
    @Test
    public void edit_promptStatesRequiredParamsAndAbsolutePath() {
        String d = edit.description();
        assertTrue(d, d.contains("必须同时提供 path（文件路径）、oldString、newString 三个参数"));
        JsonObject schema = edit.schema();
        assertTrue(schema.get("description").getAsString().contains("均为必填"));
        JsonObject props = schema.getAsJsonObject("properties");
        String pathDesc = props.getAsJsonObject("path").get("description").getAsString();
        assertTrue(pathDesc, pathDesc.contains("必填"));
        assertTrue(pathDesc, pathDesc.contains("绝对路径"));
        assertTrue(props.getAsJsonObject("oldString").get("description").getAsString().contains("必填"));
    }

    @Test
    public void edit_missingPath_returnsActionableErrorAndKeepsFile() throws Exception {
        Files.write(p("b.txt"), "abc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"oldString\":\"abc\",\"newString\":\"x\"}"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("缺少必填参数: path"));
        assertTrue(r.output, r.output.contains("{\"path\":\"src/A.java\""));
        assertEquals("abc", new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8));
    }

    @Test
    public void edit_blankNullOrWrongTypePath_isMissingNotException() throws Exception {
        Files.write(p("b.txt"), "abc".getBytes(StandardCharsets.UTF_8));
        for (String a : new String[]{
                "{\"path\":null,\"oldString\":\"abc\",\"newString\":\"x\"}",
                "{\"path\":\"\",\"oldString\":\"abc\",\"newString\":\"x\"}",
                "{\"path\":\"  \",\"oldString\":\"abc\",\"newString\":\"x\"}",
                "{\"path\":123,\"oldString\":\"abc\",\"newString\":\"x\"}"}) {
            ToolResult r = edit.execute(args(a));
            assertFalse(a, r.ok);
            assertTrue(a + " => " + r.output, r.output.contains("缺少必填参数: path"));
        }
        assertEquals("abc", new String(Files.readAllBytes(p("b.txt")), StandardCharsets.UTF_8));
    }

    @Test
    public void edit_missingNewString_namesOnlyMissingField() throws Exception {
        Files.write(p("b.txt"), "abc".getBytes(StandardCharsets.UTF_8));
        ToolResult r = edit.execute(args("{\"path\":\"b.txt\",\"oldString\":\"abc\"}"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output.contains("缺少必填参数: newString"));
        assertFalse(r.output.contains("缺少必填参数: path"));
    }
}
