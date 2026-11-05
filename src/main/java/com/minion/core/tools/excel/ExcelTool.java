package com.minion.core.tools.excel;

import com.google.gson.JsonObject;
import com.minion.core.tools.PathLocks;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.ToolContext;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Excel 工具公共基类：会话上下文、相对路径解析、读/写越界守卫与确认入口。
 * 路径语义对齐内置 Read/Write：相对路径以会话 cwd 为基准；读越界走 readAllowOutside 审批，
 * 写越界走 writeAllowOutside 审批。
 */
public abstract class ExcelTool implements Tool {

    protected final ToolContext ctx;

    protected ExcelTool(ToolContext ctx) {
        this.ctx = ctx;
    }

    protected Workspace workspace() {
        return ctx == null ? null : ctx.workspace;
    }

    protected String skillsDir() {
        return ctx == null ? null : ctx.skillsDir;
    }

    protected String tmpDir() {
        return ctx == null ? null : ctx.tmpDir;
    }

    protected ConfirmGate confirm() {
        return ctx == null ? null : ctx.confirmGate;
    }

    /** 相对路径按会话 cwd 解析为绝对路径；ctx/workspace 缺失时返回 null */
    protected Path resolvePath(String path) {
        if (path == null || path.trim().isEmpty()) return null;
        Workspace ws = workspace();
        if (ws == null) return null;
        try {
            return PathsGuard.resolve(ws.cwd().toString(), path.trim()).toAbsolutePath();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /** 会话上下文缺失（测试/异常装配路径）统一错误 */
    protected ToolResult missingContext() {
        return ToolResult.error("会话上下文缺失，无法校验 Excel 文件路径");
    }

    /**
     * 读守卫：工作区/额外放行/技能目录/会话 tmp/会话存储目录直接放行；
     * 其余路径在 readAllowOutside 开启或用户确认后放行。返回 null = 通过。
     */
    protected ToolResult guardRead(JsonObject args, Path p) {
        if (workspace() == null) return missingContext();
        ToolResult guard = PathsGuard.errorIfOutsideRead(workspace(), skillsDir(), tmpDir(), p);
        if (guard == null) return null;
        ConfirmGate gate = confirm();
        if (gate != null && gate.checkReadOutside(this, args, p.toString())) return null;
        return guard;
    }

    /**
     * 写守卫：工作区/额外放行/技能目录/会话 tmp 直接放行；
     * 其余路径在 writeAllowOutside 开启或用户确认后放行。返回 null = 通过。
     */
    protected ToolResult guardWrite(JsonObject args, Path p) {
        if (workspace() == null) return missingContext();
        ToolResult guard = PathsGuard.errorIfOutside(workspace(), skillsDir(), tmpDir(), p);
        if (guard == null) return null;
        ConfirmGate gate = confirm();
        if (gate != null && gate.checkEscapeWrite(this, args, p.toString())) return null;
        return guard;
    }

    /**
     * 写类工具路径锁：与 WriteTool/EditTool 共用 PathLocks 条带锁，串行化同批并行的
     * 读-改-写（AgentLoop 工具池并行执行）以及跨工具对同一文件的写入。
     * 必须先完成 ConfirmGate（避免持锁等用户点击）；holder[0] 非空表示已加锁，调用方 finally 解锁。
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

    /** 文件不存在时的提示：工作区外路径附带当前工作目录，避免模型编造路径（与 ReadTool 同口径） */
    protected ToolResult fileNotFound(Path p) {
        Workspace ws = workspace();
        if (ws == null) return ToolResult.error("文件不存在: " + p);
        boolean allowed = PathsGuard.inside(ws.workDir(), p)
                || PathsGuard.insideExtra(ws, p)
                || PathsGuard.insideReadExtra(ws, p)
                || PathsGuard.inside(skillsDir(), p)
                || PathsGuard.inside(tmpDir(), p)
                || (confirm() != null && confirm().readOutsideAllowed());
        if (!allowed) {
            return ToolResult.error("文件不存在: " + p
                    + "（路径在工作目录之外，访问将被拒绝。当前工作目录: " + ws.workDir() + "）");
        }
        return ToolResult.error("文件不存在: " + p);
    }

}
