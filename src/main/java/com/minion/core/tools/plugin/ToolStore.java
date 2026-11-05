package com.minion.core.tools.plugin;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.tools.db.DataSourceConfig;
import com.minion.core.tools.docx.DocxConfig;
import com.minion.core.tools.excel.ExcelConfig;
import com.minion.core.tools.ssh.SshConfig;
import com.minion.core.tools.ssh.SshConnection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 可插拔工具配置：jarDir/tools.json 单文件（仿 McpStore）。
 * 文件不存在 → 生成默认（全部工具不启用）；损坏 → 备份 .bak 后重建；写入用 .tmp + move 原子覆盖。
 */
public class ToolStore {

    public static final String FILE_NAME = "tools.json";

    /** gson 映射根对象：字段名即 JSON 顶层键名（excel/docx 声明在最前 → 生成文件顺序也是前两行） */
    private static class Root {
        ExcelConfig excel = new ExcelConfig();
        DocxConfig docx = new DocxConfig();
        DbConfig mysql = new DbConfig();
        DbConfig postgresql = new DbConfig();
        DbConfig oracle = new DbConfig();
        SshConfig ssh = new SshConfig();
    }

    private final Path file;
    private final Root root;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    private ToolStore(Path file, Root root) {
        this.file = file;
        this.root = root;
    }

    /** jar 同目录 tools.json；缺失生成默认；损坏备份 .bak 后重建 */
    public static ToolStore load(Path jarDir) {
        Path file = jarDir.resolve(FILE_NAME);
        Root loaded = null;
        if (Files.exists(file)) {
            try {
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                loaded = new Gson().fromJson(json, Root.class);
            } catch (Exception e) {
                System.err.println("[minion] tools.json 解析失败: " + e.getMessage());
            }
            if (loaded == null) backupCorrupt(file);
        }
        Root root = loaded == null ? new Root() : loaded;
        ToolStore store = new ToolStore(file, root);
        store.normalize();
        if (loaded == null) store.save();   // 缺失/损坏：立即落一份默认值
        return store;
    }

    /** tools.json 的 excel 段（可插拔工具第 1 个，设置页第一行） */
    public ExcelConfig excelConfig() { return root.excel; }

    /** tools.json 的 docx 段（可插拔工具第 2 个，设置页第二行） */
    public DocxConfig docxConfig() { return root.docx; }

    /** mysql / postgresql / oracle；未知 id 返回 null */
    public DbConfig dbConfig(String id) {
        if ("mysql".equals(id)) return root.mysql;
        if ("postgresql".equals(id)) return root.postgresql;
        if ("oracle".equals(id)) return root.oracle;
        return null;
    }

    /** tools.json 的 ssh 段（可插拔工具第 6 个） */
    public SshConfig sshConfig() { return root.ssh; }

    /** gson 可能把显式 null 写进字段（手改文件/旧版本），统一归一化为可用默认值 */
    private void normalize() {
        if (root.excel == null) root.excel = new ExcelConfig();
        if (root.docx == null) root.docx = new DocxConfig();
        for (String id : new String[]{"mysql", "postgresql", "oracle"}) {
            DbConfig db = dbConfig(id);
            if (db == null) continue;
            if (db.dataSources == null) db.dataSources = new CopyOnWriteArrayList<DataSourceConfig>();
            if (db.current == null) db.current = "";
            // current 指向已不存在的数据源（手改文件）→ 回退到第一个，与删除回退规则一致
            if (!db.current.trim().isEmpty() && db.currentDataSource() == null) {
                List<DataSourceConfig> list = db.dataSources;
                db.current = list.isEmpty() ? ""
                        : (list.get(0).name == null ? "" : list.get(0).name.trim());
            }
        }
        if (root.ssh == null) root.ssh = new SshConfig();
        SshConfig ssh = root.ssh;
        if (ssh.connections == null) ssh.connections = new CopyOnWriteArrayList<SshConnection>();
        if (ssh.current == null) ssh.current = "";
        // current 指向已不存在的连接（手改文件）→ 回退到第一个，与删除回退规则一致
        if (!ssh.current.trim().isEmpty() && ssh.currentConnection() == null) {
            List<SshConnection> list = ssh.connections;
            ssh.current = list.isEmpty() ? ""
                    : (list.get(0).name == null ? "" : list.get(0).name.trim());
        }
    }

    public void save() {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.write(tmp, gson.toJson(root).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) { }
            System.err.println("[minion] 写入 tools.json 失败: " + e.getMessage());
        }
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[minion] tools.json 损坏备份失败: " + e.getMessage());
        }
    }
}
