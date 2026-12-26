package com.minion.core.storage;

import com.google.gson.Gson;
import com.minion.core.agent.Session;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 会话落盘：原子写（tmp+rename），列表按时间倒序 */
public class SessionStore {

    private final Gson gson = new Gson();
    private final Path dir;

    public SessionStore(Path dir) { this.dir = dir; }

    public Path save(Session session) throws IOException {
        Files.createDirectories(dir);
        // 图片外置：JSON 只存资产文件名；内存里保留 base64 供请求直接使用，写盘期间临时摘除并在 finally 恢复。
        java.util.List<ImagePart> offloaded = new java.util.ArrayList<ImagePart>();
        Path assets = dir.resolve(session.id + ".assets");
        Path target = dir.resolve(session.id + ".json");
        try {
            for (Message m : session.messages) {
                if (m == null || m.images == null) continue;
                for (ImagePart ip : m.images) {
                    if (ip == null || ip.base64 == null || ip.base64.isEmpty()) continue;
                    try {
                        byte[] bytes = java.util.Base64.getDecoder().decode(ip.base64);
                        String digest = sha256(bytes);
                        String ext = ip.mime != null && ip.mime.contains("jpeg") ? ".jpg"
                                : (ip.mime != null && ip.mime.contains("gif") ? ".gif"
                                : (ip.mime != null && ip.mime.contains("webp") ? ".webp" : ".png"));
                        String assetName = digest + ext;
                        Files.createDirectories(assets);
                        Path f = assets.resolve(assetName);
                        if (!Files.exists(f)) Files.write(f, bytes);
                        ip.asset = assetName;
                        offloaded.add(ip);
                    } catch (IllegalArgumentException badBase64) {
                        // 非法/非标准 base64 不丢数据：仍按旧内联格式保存。
                    }
                }
            }
            for (ImagePart ip : offloaded) ip.base64 = null;
            String json = gson.toJson(session);
            Path tmp = dir.resolve(session.id + ".json.tmp");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            // 恢复内存 base64（无论写盘成功失败）；asset 标记保留，供下次直接引用。
            for (ImagePart ip : offloaded) {
                if (ip.base64 == null) {
                    // 原始 base64 已在上方临时清空，从资产文件读回（兼容解码结果不同的标准 base64 形式）。
                    try { ip.base64 = loadAsset(assets, ip.asset); } catch (Exception ignored) { }
                }
            }
        }
        // 轻量列表索引：恢复列表不必读取包含图片/长历史的整份 JSON。旧会话无 meta 时仍回退解析 JSON。
        Path meta = dir.resolve(session.id + ".meta");
        Files.write(meta, gson.toJson(new SessionMeta(session.id, session.createdAt,
                session.preview())).getBytes(StandardCharsets.UTF_8));
        return target;
    }

    public Session load(String id) throws IOException {
        Path f = dir.resolve(id + ".json");
        if (!Files.exists(f)) throw new IOException("会话不存在: " + id);
        String json = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        Session s = gson.fromJson(json, Session.class);
        if (s != null) hydrateAssets(s);
        return s;
    }

    private void hydrateAssets(Session s) {
        Path assets = dir.resolve(s.id + ".assets");
        if (s.messages == null) return;
        for (Message m : s.messages) {
            if (m == null || m.images == null) continue;
            for (ImagePart ip : m.images) {
                if (ip != null && (ip.base64 == null || ip.base64.isEmpty()) && ip.asset != null) {
                    try { ip.base64 = loadAsset(assets, ip.asset); }
                    catch (IOException ignored) { /* 资产丢失：保留 asset 名，界面不崩 */ }
                }
            }
        }
    }

    private static String loadAsset(Path assets, String asset) throws IOException {
        byte[] bytes = Files.readAllBytes(assets.resolve(asset));
        return java.util.Base64.getEncoder().encodeToString(bytes);
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(bytes));
        }
    }

    public List<SessionMeta> list() throws IOException {
        List<SessionMeta> metas = new ArrayList<SessionMeta>();
        if (!Files.isDirectory(dir)) return metas;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            for (Path f : stream) {
                String fileName = f.getFileName().toString();
                Path metaFile = f.resolveSibling(fileName.substring(0, fileName.length() - 5) + ".meta");
                if (Files.isRegularFile(metaFile)) {
                    try {
                        SessionMeta meta = gson.fromJson(
                                new String(Files.readAllBytes(metaFile), StandardCharsets.UTF_8),
                                SessionMeta.class);
                        if (meta != null && meta.id != null && meta.createdAt != null) {
                            metas.add(meta);
                            continue;
                        }
                    } catch (Exception ignored) { }
                }
                try {
                    Session s = gson.fromJson(
                            new String(Files.readAllBytes(f), StandardCharsets.UTF_8), Session.class);
                    if (s == null || s.id == null || s.createdAt == null) continue; // 损坏条目跳过
                    metas.add(new SessionMeta(s.id, s.createdAt, s.preview()));
                } catch (Exception ignored) {
                    // 单个文件损坏（JsonSyntaxException/JsonParseException 等）不影响整个列表
                }
            }
        }
        metas.sort(Comparator.comparing((SessionMeta m) -> m.createdAt).reversed());
        return metas;
    }

    public Session latest() throws IOException {
        List<SessionMeta> metas = list();
        if (metas.isEmpty()) return null;
        return load(metas.get(0).id);
    }

    /** 删除会话文件（不存在也静默成功） */
    public void delete(String id) throws IOException {
        Files.deleteIfExists(dir.resolve(id + ".json"));
        Files.deleteIfExists(dir.resolve(id + ".meta"));
        deleteRecursively(dir.resolve(id + ".assets"));
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        if (Files.isDirectory(root)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
                for (Path p : ds) deleteRecursively(p);
            }
        }
        Files.deleteIfExists(root);
    }

    public static class SessionMeta {
        public final String id;
        public final String createdAt;
        public final String preview;

        public SessionMeta(String id, String createdAt, String preview) {
            this.id = id;
            this.createdAt = createdAt;
            this.preview = preview;
        }
    }
}
