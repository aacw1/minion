package com.minion.core.config;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 工作空间配置：jarDir/workspace.json 单文件多工作空间；会话目录按工作空间名派生 */
public class WorkspaceManager {

    public static final String FILE_NAME = "workspace.json";
    private static final String ILLEGAL_CHARS = "[\\\\/:*?\"<>|]";

    private final Path file;
    private final List<WorkspaceConfig> workspaces = new ArrayList<WorkspaceConfig>();
    /** 当前工作空间名；无工作空间时为 null（空列表是合法状态，2026-11-05） */
    private String currentName;

    private WorkspaceManager(Path file) { this.file = file; }

    /** jar 同目录 workspace.json；缺失/损坏 → 空列表（合法的「无工作空间」态，不建默认、不落盘）；
     *  损坏备份 .bak；workspaces 键存在（含空数组）即采用 */
    public static WorkspaceManager load(Path jarDir) {
        WorkspaceManager m = new WorkspaceManager(jarDir.resolve(FILE_NAME));
        if (Files.exists(m.file)) {
            try {
                String json = new String(Files.readAllBytes(m.file), StandardCharsets.UTF_8);
                Holder h = new Gson().fromJson(json, Holder.class);
                if (h != null && h.workspaces != null) { // workspaces 键存在（含空数组）即采用
                    for (WorkspaceConfig w : h.workspaces) {
                        if (w == null || w.workSpaceName == null || w.workSpaceName.trim().isEmpty()) continue;
                        w.workSpaceName = w.workSpaceName.trim();
                        String wd = w.workDir == null ? "" : w.workDir.trim();
                        if (wd.isEmpty()) {
                            // 合法 JSON 但字段缺失不能让启动链 NPE；按文档口径回落到 jar 所在目录。
                            w.workDir = jarDir.toAbsolutePath().normalize().toString();
                        } else {
                            try {
                                w.workDir = WorkspacePaths.resolve(jarDir.toString(), wd);
                            } catch (RuntimeException badPath) {
                                w.workDir = jarDir.toAbsolutePath().normalize().toString();
                            }
                        }
                        m.workspaces.add(w);
                    }
                    if (h.currentWorkspaceName != null) m.currentName = h.currentWorkspaceName;
                }
            } catch (Exception e) {
                backupCorrupt(m.file);
            }
        }
        // 无默认补建：空列表交给正文空状态引导用户显式创建；当前名缺失/失效时回落到第一个空间
        // （列表非空 ⇒ 必须有当前空间，缺 currentWorkspaceName 键的外部手改配置也归一）
        if (m.currentName == null || m.get(m.currentName) == null) {
            m.currentName = m.workspaces.isEmpty() ? null : m.workspaces.get(0).workSpaceName;
        }
        return m;
    }

    /** 会话存储目录：jarDir/session/<workSpaceName>/ */
    public static Path sessionDirFor(Path jarDir, String workspaceName) {
        return jarDir.resolve("session").resolve(workspaceName);
    }

    /** 名称合法性：非空、无非法字符、不重名（大小写不敏感，Windows 目录安全） */
    public static boolean isValidName(String name, List<String> existing) {
        if (name == null || name.trim().isEmpty()) return false;
        // 名称以 trim 后的形式落盘；"."/".." 会让 sessionDirFor 指向上层目录，导致会话写到 jar 目录
        String trimmed = name.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)) return false;
        if (name.matches(".*" + ILLEGAL_CHARS + ".*")) return false;
        for (String e : existing) {
            if (e != null && e.equalsIgnoreCase(name)) return false;
        }
        return true;
    }

    public List<WorkspaceConfig> list() { return new ArrayList<WorkspaceConfig>(workspaces); }

    public WorkspaceConfig get(String name) {
        for (WorkspaceConfig w : workspaces) {
            if (w.workSpaceName.equals(name)) return w;
        }
        return null;
    }

    public WorkspaceConfig current() { return get(currentName); }

    public String currentName() { return currentName; }

    /**
     * 新建工作空间。false = 名称非法/重名，或路径不合法（校验见 {@link #pathsUsable}：
     * 项目路径**必填且必须是已存在的文件夹**——它是文件工具与 Bash 的守卫边界；
     * 主说明文件可选，填了必须是已存在的文件；技能路径可选，填了必须是文件夹）。
     */
    public boolean add(String name, String workDir, String projectMd, String projectSkillsDir) {
        if (name == null) return false;
        name = name.trim(); // 先 trim 再校验/存储
        if (!isValidName(name, names())) return false;
        WorkspaceConfig c = new WorkspaceConfig(name, trimOrNull(workDir), trimOrNull(projectMd),
                trimOrNull(projectSkillsDir));
        if (!pathsUsable(c)) return false;
        workspaces.add(c);
        if (currentName == null) currentName = name; // 首个空间自动成为当前，省一次点击
        save();
        return true;
    }

    /**
     * 路径字段合法性：项目路径必须是已存在文件夹；主说明文件可选，填了必须是**已存在的文件**
     * （指向文件夹或不存在都让提示词静默失效，宁可拒绝）；项目级技能路径可选，填了也必须是文件夹。
     */
    private static boolean pathsUsable(WorkspaceConfig c) {
        if (!WorkspacePaths.isExistingDir(c.workDir, null)) return false;
        if (c.projectMd != null && !WorkspacePaths.isExistingFile(c.projectMd, WorkspacePaths.workDirAbs(c))) {
            return false;
        }
        return c.projectSkillsDir == null
                || WorkspacePaths.isExistingDir(c.projectSkillsDir, WorkspacePaths.workDirAbs(c));
    }

    public boolean rename(String oldName, String newName) {
        if (get(oldName) == null) return false;
        if (newName == null) return false;
        newName = newName.trim(); // 先 trim 再校验
        if (!isValidName(newName, namesExcept(oldName))) return false;
        WorkspaceConfig w = get(oldName);
        w.workSpaceName = newName;
        // 会话目录随工作空间名迁移（目录不存在则跳过）
        Path oldDir = sessionDirFor(file.getParent(), oldName);
        Path newDir = sessionDirFor(file.getParent(), newName);
        if (Files.isDirectory(oldDir)) {
            try {
                Files.move(oldDir, newDir);
            } catch (IOException e) {
                w.workSpaceName = oldName; // 迁移失败回滚
                return false;
            }
        }
        if (oldName.equals(currentName)) currentName = newName;
        save();
        return true;
    }

    /**
     * 覆盖式更新三个路径字段。false = 空间不存在，或路径不合法（校验同 {@link #pathsUsable}：
     * 项目路径必须是已存在文件夹，主说明文件填了必须是已存在文件，技能路径填了也必须是文件夹）；
     * 拒绝时不落盘，原配置不变。
     */
    public boolean update(String name, String workDir, String projectMd, String projectSkillsDir) {
        WorkspaceConfig w = get(name);
        if (w == null) return false;
        WorkspaceConfig c = new WorkspaceConfig(name, trimOrNull(workDir), trimOrNull(projectMd),
                trimOrNull(projectSkillsDir));
        if (!pathsUsable(c)) return false;
        w.workDir = c.workDir;
        w.projectMd = c.projectMd;
        w.projectSkillsDir = c.projectSkillsDir;
        save();
        return true;
    }

    /** 删除工作空间：允许删到空列表（空列表 = 回到正文空状态引导） */
    public boolean remove(String name) {
        WorkspaceConfig w = get(name);
        if (w == null) return false;
        int idx = workspaces.indexOf(w);
        workspaces.remove(idx);
        if (name.equals(currentName)) { // 反向写：currentName 为 null 时不 NPE
            currentName = workspaces.isEmpty() ? null
                    : workspaces.get(Math.min(idx, workspaces.size() - 1)).workSpaceName;
        }
        try {
            Path sessionRoot = file.getParent().resolve("session").normalize();
            Path dir = sessionDirFor(file.getParent(), name).normalize();
            if (dir.startsWith(sessionRoot) && !dir.equals(sessionRoot)) { // 防旧配置里的 "."/".." 删到 jar 目录
                deleteRecursively(dir);
            }
        } catch (IOException ignored) {
            // 目录删除失败不阻断配置删除
        }
        save();
        return true;
    }

    public void setCurrent(String name) {
        if (get(name) == null) return;
        currentName = name;
        save();
    }

    /** 移动工作空间顺序（UI 拖拽排序）；名字不存在或索引越界返回 false；位置不变视为成功不落盘 */
    public boolean move(String name, int newIndex) {
        WorkspaceConfig w = get(name);
        if (w == null) return false;
        if (newIndex < 0 || newIndex >= workspaces.size()) return false;
        int from = workspaces.indexOf(w);
        if (from == newIndex) return true;
        workspaces.remove(from);
        workspaces.add(newIndex, w);
        save();
        return true;
    }

    private List<String> names() {
        List<String> n = new ArrayList<String>();
        for (WorkspaceConfig w : workspaces) n.add(w.workSpaceName);
        return n;
    }

    /** 空白→null：三个路径字段统一走这里，空白等价未配置 */
    private static String trimOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private List<String> namesExcept(String name) {
        List<String> n = names();
        n.remove(name);
        return n;
    }

    private void save() {
        // 原子写：先写 *.tmp 再 move 覆盖，避免半截文件；失败清理 tmp
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Holder h = new Holder();
            h.workspaces = workspaces;
            h.currentWorkspaceName = currentName;
            Files.createDirectories(file.getParent());
            Files.write(tmp, new Gson().toJson(h).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) { }
            System.err.println("[minion] 写入 workspace.json 失败: " + e.getMessage());
        }
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // 备份失败仅告警，load 仍继续重建默认
            System.err.println("[minion] workspace.json 损坏备份失败: " + e.getMessage());
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        // JDK8 无 walk 排序便利，用递归
        if (Files.isDirectory(root)) {
            try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
                for (Path p : ds) deleteRecursively(p);
            }
        }
        Files.deleteIfExists(root);
    }

    private static class Holder {
        List<WorkspaceConfig> workspaces;
        String currentWorkspaceName;
    }
}
