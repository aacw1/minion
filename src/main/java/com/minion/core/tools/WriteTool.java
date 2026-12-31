package com.minion.core.tools;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** 写文件：新建或整文件覆盖文本。 */
public class WriteTool implements Tool {

    private final Workspace workspace;

    public WriteTool(Workspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public String name() { return "Write"; }

    @Override
    public String description() {
        return "新建或整文件覆盖文本（UTF-8，自动建父目录）。"
                + "局部修改或保留原编码/换行请用 Edit。";
    }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.builder("写入文件（整文件覆盖）")
                .string("path", "必填：目标文件路径（相对路径以会话当前目录为基准；也可用绝对路径）")
                .string("content", "必填：完整文件内容（UTF-8）；不是追加内容")
                .required("path", "content")
                .build();
    }

    @Override
    public ToolResult execute(JsonObject args) throws IOException {
        if (!args.has("path") || !args.has("content")) return ToolResult.error("缺少 path/content 参数");
        Path p = workspace.resolve(args.get("path").getAsString());
        if (Files.exists(p) && Files.isDirectory(p)) return ToolResult.error("是目录: " + p);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        String content = args.get("content").getAsString();
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        // 原子写 + 进程内路径锁：同一条消息里的多个 tool_call 会并行执行（AgentLoop:661-665），
        // 覆盖写同一文件时直接 Files.write 会交错写同一 inode，产生丢更新与残留尾部
        ReentrantLock lock = PathLocks.forPath(p);
        try {
            if (!lock.tryLock(PathLocks.WAIT_SECONDS, TimeUnit.SECONDS)) {
                return ToolResult.error("文件正被其他操作占用，稍后重试: " + p);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("写入被取消（等待文件锁时线程中断）: " + p);
        }
        try {
            AtomicFiles.writeBytes(p, data);
        } finally {
            lock.unlock();
        }
        return ToolResult.success("已写入 " + p + " (" + content.length() + " 字符)");
    }
}
