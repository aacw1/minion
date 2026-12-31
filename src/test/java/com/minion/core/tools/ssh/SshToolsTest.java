package com.minion.core.tools.ssh;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 工具层不触网错误路径：未选连接 / 缺参 / 不可达连接。 */
public class SshToolsTest {

    private static JsonObject json(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
        return o;
    }

    private static ToolContext ctx(Path work, Path tmp) throws IOException {
        Workspace ws = new Workspace(work.toString());
        return new ToolContext(ws, tmp == null ? null : tmp.toString());
    }

    private static SshConfig configWithUnreachable() {
        SshConfig cfg = new SshConfig();
        SshConnection c = new SshConnection("bad", "127.0.0.1", 1, "u", "p", "", "");
        cfg.connections.add(c);
        cfg.current = "bad";
        return cfg;
    }

    @Test
    public void noConnectionReturnsGuidance() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        SshConfig cfg = new SshConfig();
        SshTool[] tools = {new SshExecTool(cfg, ctx(work, null), new SshExecutor()),
                new SftpLsTool(cfg, ctx(work, null), new SshExecutor())};
        for (SshTool t : tools) {
            ToolResult r = t.execute(json("path", "/", "command", "ls"));
            assertFalse(r.ok);
            assertTrue(r.output.contains("未选择连接"));
        }
    }

    @Test
    public void missingRequiredParamsRejectedBeforeNetwork() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        ToolContext c = ctx(work, null);
        SshConfig cfg = configWithUnreachable();
        SshTool t = new SshExecTool(cfg, c, new SshExecutor());
        ToolResult r = t.execute(new JsonObject());
        assertFalse(r.ok);
        assertTrue(r.output.contains("command"));
    }

    @Test
    public void unreachableConnectionProducesReadableError() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        ToolContext c = ctx(work, Files.createTempDirectory("ssh-tmp"));
        SshConfig cfg = configWithUnreachable();
        ToolResult r = new SshExecTool(cfg, c, new SshExecutor()).execute(json("command", "ls"));
        assertFalse(r.ok);
        assertFalse(r.output.contains("com.jcraft"));
        assertTrue(r.output.length() < 500);
    }

    @Test
    public void sftpLocalOutsideWorkspace_isNotBlockedByPathGuard() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        Path outside = Files.createTempFile("ssh-outside-", ".txt");
        try {
            ToolContext c = ctx(work, null);
            SshConfig cfg = configWithUnreachable();
            SftpPutTool put = new SftpPutTool(cfg, c, new SshExecutor());
            assertFalse(put.description().contains("工作区"));
            assertFalse(put.description().contains("确认"));
            assertFalse(new SftpGetTool(cfg, c, new SshExecutor()).description().contains("越界"));
            ToolResult r = put.execute(json("localPath", outside.toString(), "remotePath", "/tmp/x"));
            assertFalse("不可达连接应失败", r.ok);
            assertFalse("本地路径不应再被工作区守卫拒绝: " + r.output, r.output.contains("工作区"));
            assertFalse("不应提示越界: " + r.output, r.output.contains("越界"));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    /** SFTP 的路径/覆盖/递归等细则在各字段说明里，不再只堆在顶层描述 */
    @Test
    public void sftpSchemasCarryFieldDescriptions() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        ToolContext c = ctx(work, null);
        SshConfig cfg = new SshConfig();
        SshTool[] tools = {
                new SftpGetTool(cfg, c, new SshExecutor()), new SftpPutTool(cfg, c, new SshExecutor()),
                new SftpMkdirTool(cfg, c, new SshExecutor()), new SftpRenameTool(cfg, c, new SshExecutor()),
                new SftpRmTool(cfg, c, new SshExecutor())};
        for (SshTool t : tools) {
            JsonObject props = t.schema().getAsJsonObject("properties");
            for (String name : props.keySet()) {
                assertTrue(t.name() + "." + name + " 必须有字段说明",
                        props.getAsJsonObject(name).has("description"));
            }
        }
    }

    @Test
    public void schemaDeclaresTimeoutTypeAndSftpLsPathOptional() throws Exception {
        Path work = Files.createTempDirectory("ssh-tool-test");
        ToolContext c = ctx(work, null);
        SshConfig cfg = configWithUnreachable();
        JsonObject execProps = new SshExecTool(cfg, c, new SshExecutor())
                .schema().getAsJsonObject("properties");
        assertEquals("integer", execProps.getAsJsonObject("timeoutSeconds").get("type").getAsString());
        assertTrue(execProps.getAsJsonObject("command").has("description"));
        assertTrue(execProps.getAsJsonObject("timeoutSeconds").has("description"));

        JsonObject lsSchema = new SftpLsTool(cfg, c, new SshExecutor()).schema();
        JsonObject lsProps = lsSchema.getAsJsonObject("properties");
        assertEquals("string", lsProps.getAsJsonObject("path").get("type").getAsString());
        assertTrue("path 须有字段说明", lsProps.getAsJsonObject("path").has("description"));
        assertFalse("描述声明 path 可省略，schema 不得再把它设为必填",
                lsSchema.has("required"));
    }

}
