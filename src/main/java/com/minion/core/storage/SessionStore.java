package com.minion.core.storage;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.Session;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话落盘：基础快照为原子写 JSON；消息/元数据的新修订追加到 JSONL，周期或结构变化时重写快照。
 * 旧格式（只有整份 JSON、无 persistRevision/jsonl）完全兼容。
 */
public class SessionStore {

    /** 每多少条增量记录强制重写一次完整快照，控制日志长度与恢复耗时。 */
    static final int SNAPSHOT_EVERY = 20;

    private final Gson gson = new Gson();
    private final Path dir;
    /** 仅内存：某个会话上次成功持久化的消息前缀指纹，用于判定下一次是追加还是必须全量快照。 */
    private final Map<String, AppendState> states = new HashMap<String, AppendState>();

    public SessionStore(Path dir) { this.dir = dir; }

    private static final class AppendState {
        long revision;
        int messageCount;
        List<Integer> fingerprints;
        int deltasSinceSnapshot;
        AppendState(long revision, int messageCount, List<Integer> fingerprints, int deltasSinceSnapshot) {
            this.revision = revision;
            this.messageCount = messageCount;
            this.fingerprints = fingerprints;
            this.deltasSinceSnapshot = deltasSinceSnapshot;
        }
    }

    private static final class Offloaded {
        final ImagePart part;
        final String originalBase64;
        Offloaded(ImagePart part, String originalBase64) {
            this.part = part;
            this.originalBase64 = originalBase64;
        }
    }

    public synchronized Path save(Session session) throws IOException {
        Files.createDirectories(dir);
        if (session.messages == null) session.messages = new ArrayList<Message>();
        int total = session.messages.size();
        AppendState st = states.get(session.id);
        List<Integer> fps = fingerprints(session.messages);
        boolean prefixOk = st != null && st.messageCount <= total
                && prefixEquals(fps, st.fingerprints, st.messageCount);
        boolean snapshot = st == null || !prefixOk || st.deltasSinceSnapshot >= SNAPSHOT_EVERY;
        List<Offloaded> offloaded = offloadImages(session);
        long newRev;
        try {
            newRev = snapshot ? writeSnapshot(session, st) : appendDelta(session, st);
        } finally {
            restoreImages(offloaded);
        }
        // 基线指纹必须在资产外置与恢复之后计算：ImagePart.asset 会被写入内存对象，若用写前快照会误判前缀变化。
        List<Integer> afterFingerprints = fingerprints(session.messages);
        if (snapshot) {
            states.put(session.id, new AppendState(newRev, total, afterFingerprints, 0));
            try { Files.deleteIfExists(journalOf(session.id)); } catch (IOException ignored) { }
        } else {
            st.revision = newRev;
            st.messageCount = total;
            st.fingerprints = afterFingerprints;
            st.deltasSinceSnapshot++;
        }
        // 轻量列表索引：恢复列表不必读取包含图片/长历史的整份 JSON。旧会话无 meta 时仍回退解析 JSON。
        Path meta = dir.resolve(session.id + ".meta");
        Files.write(meta, gson.toJson(new SessionMeta(session.id, session.createdAt,
                session.preview())).getBytes(StandardCharsets.UTF_8));
        return dir.resolve(session.id + ".json");
    }

    private Path journalOf(String id) { return dir.resolve(id + ".jsonl"); }

    /** 全量快照：唯一临时文件 + 原子替换；修订号写在快照内，用于忽略日志中已被快照覆盖的旧记录。 */
    private long writeSnapshot(Session session, AppendState st) throws IOException {
        long base = st == null ? session.persistRevision : st.revision;
        long newRev = base + 1;
        long prev = session.persistRevision;
        session.persistRevision = newRev;
        try {
            String json = gson.toJson(session);
            Path tmp = dir.resolve(session.id + ".json.tmp");
            Path target = dir.resolve(session.id + ".json");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return newRev;
        } catch (IOException | RuntimeException e) {
            session.persistRevision = prev;
            throw e;
        }
    }

    /**
     * 增量记录：完整元数据 + 仅本次新增的消息前缀（从上次已持久化的 messageCount 开始）。
     * 尾部消息临时替换为增量切片后序列化，最后恢复原列表，不改变调用方持有的 Session 引用。
     */
    private long appendDelta(Session session, AppendState st) throws IOException {
        long newRev = st.revision + 1;
        long prev = session.persistRevision;
        List<Message> all = session.messages;
        session.messages = new ArrayList<Message>(all.subList(st.messageCount, all.size()));
        session.persistRevision = newRev;
        String line;
        try {
            JsonObject obj = gson.toJsonTree(session).getAsJsonObject();
            obj.addProperty("_type", "delta");
            line = gson.toJson(obj);
        } finally {
            session.messages = all;
            session.persistRevision = prev;
        }
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        Files.write(journalOf(session.id), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        session.persistRevision = newRev;
        return newRev;
    }

    private List<Integer> fingerprints(List<Message> messages) {
        List<Integer> out = new ArrayList<Integer>(messages.size());
        for (Message m : messages) out.add(m == null ? 0 : gson.toJson(m).hashCode());
        return out;
    }

    private static boolean prefixEquals(List<Integer> current, List<Integer> baseline, int count) {
        if (current.size() < count || baseline.size() < count) return false;
        for (int i = 0; i < count; i++) {
            if (!current.get(i).equals(baseline.get(i))) return false;
        }
        return true;
    }

    /** 图片外置：只有实际出现的内联 base64 才解码落资产文件，成功后临时从内存对象摘除供 JSON 引用保存。 */
    private List<Offloaded> offloadImages(Session session) throws IOException {
        List<Offloaded> out = new ArrayList<Offloaded>();
        Path assets = dir.resolve(session.id + ".assets");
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
                    out.add(new Offloaded(ip, ip.base64));
                } catch (IllegalArgumentException badBase64) {
                    // 非法/非标准 base64 不丢数据：仍按旧内联格式保存。
                }
            }
        }
        for (Offloaded o : out) o.part.base64 = null;
        return out;
    }

    private static void restoreImages(List<Offloaded> offloaded) {
        for (Offloaded o : offloaded) o.part.base64 = o.originalBase64;
    }

    public synchronized Session load(String id) throws IOException {
        Path f = dir.resolve(id + ".json");
        if (!Files.exists(f)) throw new IOException("会话不存在: " + id);
        String json = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        JsonObject base = JsonParser.parseString(json).getAsJsonObject();
        long revision = replayJournal(base, id);
        if (revision > 0) base.addProperty("persistRevision", revision);
        Session s = gson.fromJson(base, Session.class);
        if (s != null) {
            if (s.messages == null) s.messages = new ArrayList<Message>();
            hydrateAssets(s);
            states.put(s.id, new AppendState(s.persistRevision, s.messages.size(), fingerprints(s.messages), 0));
        }
        return s;
    }

    /**
     * 重放 JSONL：仅接受 revision 严格连续的记录；被损坏或截断的尾部行直接停止重放，返回最后一条完整修订。
     * 快照修订之后的旧日志记录（压缩/重写快照后可能因异常残留）按 revision 跳过。
     */
    private long replayJournal(JsonObject base, String id) {
        Path log = journalOf(id);
        if (!Files.isRegularFile(log)) return base.has("persistRevision") && !base.get("persistRevision").isJsonNull()
                ? base.get("persistRevision").getAsLong() : 0L;
        long cur = base.has("persistRevision") && !base.get("persistRevision").isJsonNull()
                ? base.get("persistRevision").getAsLong() : 0L;
        JsonArray msgs = base.get("messages") != null && base.get("messages").isJsonArray()
                ? base.getAsJsonArray("messages") : new JsonArray();
        if (!base.has("messages")) base.add("messages", msgs);
        try (BufferedReader reader = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                JsonObject rec;
                try {
                    rec = JsonParser.parseString(line).getAsJsonObject();
                } catch (RuntimeException corruptTail) {
                    break; // 崩溃留下的半行/截断尾部：保留此前完整记录
                }
                if (!rec.has("_type") || !"delta".equals(rec.get("_type").getAsString())) continue;
                long rev = rec.has("persistRevision") && !rec.get("persistRevision").isJsonNull()
                        ? rec.get("persistRevision").getAsLong() : -1L;
                if (rev <= cur) continue;
                if (rev != cur + 1) break;
                if (rec.has("messages") && rec.get("messages").isJsonArray()) {
                    for (JsonElement el : rec.getAsJsonArray("messages")) msgs.add(el);
                }
                for (Map.Entry<String, JsonElement> e : rec.entrySet()) {
                    String k = e.getKey();
                    if ("messages".equals(k) || "_type".equals(k)) continue;
                    base.add(k, e.getValue());
                }
                cur = rev;
            }
        } catch (IOException ignored) { }
        return cur;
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

    public synchronized List<SessionMeta> list() throws IOException {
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

    /** 删除会话文件（不存在也静默成功）：快照、索引、增量日志与资产目录一并清理。 */
    public synchronized void delete(String id) throws IOException {
        states.remove(id);
        Files.deleteIfExists(dir.resolve(id + ".json"));
        Files.deleteIfExists(dir.resolve(id + ".meta"));
        Files.deleteIfExists(journalOf(id));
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
