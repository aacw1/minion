package com.minion.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 配置：classpath 默认值 + 外部覆盖（jar 同目录 config.properties，首启自动生成） */
public class Config {

    public static final String EXTERNAL_FILE_NAME = "config.properties";
    private static final String DEFAULT_RESOURCE = "/config.properties";

    private final Map<String, String> props = new HashMap<String, String>();
    private final Path externalFile;

    private Config(Path externalFile) { this.externalFile = externalFile; }

    public static Config load() { return load(jarDir()); }

    /** @param overrideDir 外部配置文件所在目录（测试注入） */
    public static Config load(Path overrideDir) {
        return load(overrideDir, DEFAULT_RESOURCE);
    }

    /** @param defaultResource 默认值资源路径（测试注入纯净默认值，避免读到本机真实配置） */
    static Config load(Path overrideDir, String defaultResource) {
        Config c = new Config(overrideDir.resolve(EXTERNAL_FILE_NAME));
        loadResource(c.props, defaultResource);
        if (Files.exists(c.externalFile)) {
            loadFile(c.props, c.externalFile);
        } else {
            try {
                Files.createDirectories(overrideDir);
                String defaults = new String(
                        readResource(defaultResource), StandardCharsets.UTF_8);
                Files.write(c.externalFile, defaults.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                System.err.println("[minion] 无法生成外部配置文件: " + e.getMessage());
            }
        }
        return c;
    }

    /** jar 所在目录（workspace.json/model.json/会话目录的基准） */
    public static Path jarDir() {
        try {
            Path p = Paths.get(Config.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return p.getParent() != null ? p.getParent() : Paths.get(".");
        } catch (Exception e) { return Paths.get("."); }
    }

    private static byte[] readResource(String name) throws IOException {
        java.io.InputStream in = Config.class.getResourceAsStream(name);
        if (in == null) throw new IOException("missing resource " + name);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void loadResource(Map<String, String> m, String resource) {
        try { loadLines(m, new String(readResource(resource), StandardCharsets.UTF_8).split("\\r?\\n")); }
        catch (IOException e) { throw new IllegalStateException("默认配置缺失", e); }
    }

    private static void loadFile(Map<String, String> m, Path f) {
        try { loadLines(m, Files.readAllLines(f, StandardCharsets.UTF_8).toArray(new String[0])); }
        catch (IOException e) { System.err.println("[minion] 读取外部配置失败: " + e.getMessage()); }
    }

    private static void loadLines(Map<String, String> m, String[] lines) {
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int i = line.indexOf('=');
            if (i <= 0) continue;
            m.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
    }

    public String get(String key, String def) {
        String v = props.get(key);
        return v == null || v.isEmpty() ? def : v;
    }

    public String skillsDir()    { return get("skills.dir", "./skills"); }

    /** 工具空输出占位：true 时成功空输出发送「输出内容为空」占位（服务端校验通过+模型可识别）；默认 false */
    public boolean emptyOutputPlaceholder() { return Boolean.parseBoolean(get("agent.emptyOutput.placeholder", "false")); }
    /** 任务结束协议（弱模型兼容）：true 时注册 FinishTask，纯正文停轮自动续跑；
     *  false=完全退回旧行为（不注入结束提示/不自动续跑）。默认 true；新会话或重启后生效 */
    public boolean finishProtocolEnabled() { return Boolean.parseBoolean(get("agent.finishProtocol.enabled", "true")); }
    /** 输入框发送键：true=Enter 发送（Ctrl+Enter 换行）；false=Ctrl+Enter 发送（Enter 换行）；无键（空/旧配置）默认 true */
    public boolean enterSends() { return Boolean.parseBoolean(get("input.enterSends", "true")); }

    public Path externalFile() { return externalFile; }

    /**
     * 运行时写回配置：更新内存 + 重写外部 config.properties（保留注释行，替换/追加 key 行）。
     * 除 skills.dir（新会话生效）等另有说明的键外，其它键每次使用即读内存，立即生效。
     */
    public boolean set(String key, String value) {
        final String previous = props.get(key);
        props.put(key, value);
        try {
            List<String> lines = Files.exists(externalFile)
                    ? Files.readAllLines(externalFile, StandardCharsets.UTF_8)
                    : new java.util.ArrayList<String>();
            StringBuilder sb = new StringBuilder();
            boolean replaced = false;
            for (String line : lines) {
                if (line.trim().startsWith(key + "=")) {
                    sb.append(key).append('=').append(value).append('\n');
                    replaced = true;
                } else {
                    sb.append(line).append('\n');
                }
            }
            if (!replaced) sb.append(key).append('=').append(value).append('\n');
            if (externalFile.getParent() != null) Files.createDirectories(externalFile.getParent());
            java.nio.file.Path tmp = externalFile.resolveSibling(".mn-config-"
                    + Long.toHexString(System.nanoTime()) + ".tmp");
            try {
                Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
                try {
                    Files.move(tmp, externalFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, externalFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
        } catch (IOException e) {
            if (previous == null) props.remove(key); else props.put(key, previous);
            System.err.println("[minion] 写入配置失败: " + e.getMessage());
            return false;
        }
        return true;
    }

}
