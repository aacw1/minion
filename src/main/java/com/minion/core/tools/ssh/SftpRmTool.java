package com.minion.core.tools.ssh;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.ToolResult;

/** SFTP 删除：文件 / 空目录（不递归；递归删除交给 SshExec rm -rf） */
public class SftpRmTool extends SshTool {

    public SftpRmTool(SshConfig config, ToolContext ctx, SshExecutor executor) {
        super(config, ctx, executor);
    }

    @Override public String name() { return "SftpRm"; }

    @Override
    public String description() {
        SshConnection c = current();
        if (c == null) {
            return "删除 ssh 当前连接的远端文件或空目录（当前未选择 ssh 连接）。";
        }
        return "删除 ssh 当前连接（" + c.label() + "）的远端文件或空目录（不可恢复）。";
    }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("SFTP 删除远端文件或空目录",
                new String[][]{{"path", "远端路径（仅文件或空目录；非空目录会失败，递归删除用 SshExec 执行 rm -rf）"}},
                new String[]{"path"});
    }

    @Override
    public ToolResult execute(JsonObject args) {
        SshConnection c = current();
        if (c == null) return noConnectionError();
        if (args == null || !args.has("path")) return ToolResult.error("缺少 path 参数");
        String path = args.get("path").getAsString().trim();
        if (path.isEmpty()) return ToolResult.error("path 不能为空");
        try {
            return ToolResult.success(executor.rm(c, path));
        } catch (SshOpException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
