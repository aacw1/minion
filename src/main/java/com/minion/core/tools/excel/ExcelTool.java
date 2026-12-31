package com.minion.core.tools.excel;

import com.minion.core.tools.PathLocks;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.ToolContext;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Excel 工具公共基类：会话上下文、相对路径解析、写路径锁。 */
public abstract class ExcelTool implements Tool {

    protected final ToolContext ctx;

    protected ExcelTool(ToolContext ctx) {
        this.ctx = ctx;
    }

    protected Workspace workspace() {
        return ctx == null ? null : ctx.workspace;
    }

    /** 相对路径按会话 cwd 解析为绝对路径；ctx/workspace 缺失时返回 null */
    protected Path resolvePath(String path) {
        if (path == null || path.trim().isEmpty()) return null;
        Workspace ws = workspace();
        if (ws == null) return null;
        try {
            return ws.resolve(path.trim());
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /** 会话上下文缺失（测试/异常装配路径）统一错误 */
    protected ToolResult missingContext() {
        return ToolResult.error("会话上下文缺失，无法校验 Excel 文件路径");
    }

    /**
     * 写类工具路径锁：与 WriteTool/EditTool 共用 PathLocks 条带锁，串行化同批并行的
     * 读-改-写（AgentLoop 工具池并行执行）以及跨工具对同一文件的写入。
     * holder[0] 非空表示已加锁，调用方 finally 解锁。
     */
    protected ToolResult acquirePathLock(Path p, ReentrantLock[] holder) {
        ReentrantLock lock = PathLocks.forPath(p);
        try {
            if (!lock.tryLock(PathLocks.waitSeconds(), TimeUnit.SECONDS)) {
                return ToolResult.error("文件正被其他操作占用，稍后重试: " + p);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("操作被取消（等待文件锁时线程中断）: " + p);
        }
        holder[0] = lock;
        return null;
    }

    protected static void releasePathLock(ReentrantLock[] holder) {
        if (holder != null && holder.length > 0 && holder[0] != null) {
            holder[0].unlock();
            holder[0] = null;
        }
    }

    protected ToolResult fileNotFound(Path p) {
        return ToolResult.error("文件不存在: " + p);
    }

}
