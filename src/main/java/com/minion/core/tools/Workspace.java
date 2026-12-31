package com.minion.core.tools;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 会话级工作目录：workDir 为初始工作目录，cwd 可变（Bash 纯 cd 更新，初始 = workDir）。
 * Bash 与文件工具共用同一实例:cd 后相对路径行为与 shell 一致。
 * 产品为完全授权模式，cwd 可切换到任意已存在的本地目录。
 */
public class Workspace {

    /** workDir 可变（工作空间路径修改实时生效；volatile 供会话线程读） */
    private volatile String workDir;
    private volatile Path cwd;

    public Workspace(String workDir) {
        this.workDir = workDir;
        this.cwd = Paths.get(workDir).toAbsolutePath().normalize();
    }

    public String workDir() { return workDir; }

    public Path cwd() { return cwd; }

    /**
     * 热更新工作区根目录（设置窗修改 work.dir 实时生效）：回到新根作为当前目录。
     * 运行中会话的 Bash/文件工具共用本实例，下一轮工具调用即使用新的初始目录。
     */
    public synchronized void setWorkDir(String newDir) {
        if (newDir == null || newDir.trim().isEmpty()) return;
        this.workDir = newDir;
        resetCwd();
    }

    /**
     * 切换当前目录。成功返回新 cwd；目标不存在或不是目录返回 null（不切换）。
     * 空串/空白表示回到工作区根。
     */
    public Path cd(String path) {
        Path target;
        if (path == null || path.trim().isEmpty()) {
            target = root();
        } else {
            target = cwd.resolve(path).normalize().toAbsolutePath();
        }
        if (!Files.isDirectory(target)) return null;
        cwd = target;
        return cwd;
    }

    /** 相对当前目录解析路径；绝对路径原样规范化 */
    public Path resolve(String path) {
        Path p = Paths.get(path);
        return (p.isAbsolute() ? p : cwd.resolve(p)).normalize().toAbsolutePath();
    }

    /** 恢复会话时用：路径有效则恢复，无效（已删除）保持现状 */
    public void restore(String cwdStr) {
        if (cwdStr == null || cwdStr.isEmpty()) return;
        try {
            Path p = Paths.get(cwdStr).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) cwd = p;
        } catch (InvalidPathException ignored) {
            // 历史 cwd 含非法字符：保持当前目录
        }
    }

    private Path root() {
        return Paths.get(workDir).toAbsolutePath().normalize();
    }

    /** 回到工作区根(新会话/清理时用) */
    public void resetCwd() {
        cwd = Paths.get(workDir).toAbsolutePath().normalize();
    }
}
