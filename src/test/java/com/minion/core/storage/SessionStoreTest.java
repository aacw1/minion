package com.minion.core.storage;

import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SessionStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Session makeSession() {
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        // 顺序对齐断言：0=摘要, 1=assistant(思考过程), 2=assistant(toolCalls), 3=user, 4=toolResult
        com.minion.core.llm.Usage u = new com.minion.core.llm.Usage();
        u.inputTokens = 7;
        u.outputTokens = 3;
        u.reasoningTokens = 2;
        s.usage.record(u); // usage 必须随会话持久化（T21 M6）
        Message sum = Message.user("【摘要】旧历史");
        sum.summary = true;
        s.messages.add(sum);
        Message a = Message.assistant("已分析");
        a.reasoningContent = "思考过程"; // 关键：reasoning 必须持久化
        s.messages.add(a);
        ToolCall tc = new ToolCall();
        tc.id = "c1"; tc.name = "Read"; tc.arguments = "{}";
        Message a2 = Message.assistant(null);
        a2.toolCalls = Collections.singletonList(tc);
        s.messages.add(a2);
        s.messages.add(Message.user("你好"));
        s.messages.add(Message.toolResult("c1", "Read", "内容"));
        return s;
    }

    @Test
    public void saveLoad_roundTrip() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        Session s = makeSession();
        store.save(s);

        Session loaded = store.load(s.id);
        assertEquals(s.id, loaded.id);
        assertEquals(5, loaded.messages.size());
        assertEquals("思考过程", loaded.messages.get(1).reasoningContent);
        assertEquals("c1", loaded.messages.get(2).toolCalls.get(0).id);
        assertTrue(loaded.messages.get(0).summary);
        assertEquals(Message.Role.TOOL, loaded.messages.get(4).role);
        assertEquals(tmp.getRoot().getPath(), loaded.workDir);
        assertEquals(10, loaded.usage.sessionTotal());
        assertEquals(2, loaded.usage.sessionThinking());
    }

    /** 结束协议：nudge 标记随会话落盘/恢复保留（回放、预览过滤都依赖它） */
    @Test
    public void saveLoad_nudgeMarkerRoundTrip() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        s.messages.add(Message.user("做"));
        s.messages.add(Message.assistant("先说明"));
        s.messages.add(Message.nudge("[系统提示 1/3] 请继续"));
        store.save(s);

        Session loaded = store.load(s.id);
        assertEquals(3, loaded.messages.size());
        Message n = loaded.messages.get(2);
        assertEquals(Message.Role.USER, n.role);
        assertTrue(n.nudge);
        assertFalse(n.supplement);
        assertEquals("[系统提示 1/3] 请继续", n.content);
        assertEquals("做", loaded.preview());
    }

    /** S6：目录中单个损坏 .json 文件不影响 list()/latest()，正常条目仍在 */
    @Test
    public void list_skipsCorruptFiles() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("sessions");
        SessionStore store = new SessionStore(dir);
        Session a = makeSession();
        store.save(a);
        // 非法 JSON
        Files.write(dir.resolve("broken.json"),
                "{not-json".getBytes(StandardCharsets.UTF_8));
        // 合法 JSON 但缺 id/createdAt（旧格式/损坏条目）
        Files.write(dir.resolve("noid.json"),
                "{\"messages\":[]}".getBytes(StandardCharsets.UTF_8));
        List<SessionStore.SessionMeta> list = store.list();
        assertEquals(1, list.size());
        assertEquals(a.id, list.get(0).id);
        assertFalse(list.get(0).preview.isEmpty());
        assertEquals(a.id, store.latest().id); // latest() 同样不受损坏文件影响
    }

    @Test
    public void list_sortedByNewest() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        Session a = makeSession();
        Session b = makeSession();
        // 手动保证时间序：写两次
        store.save(a);
        Thread.sleep(1100);
        store.save(b);
        List<SessionStore.SessionMeta> list = store.list();
        assertEquals(2, list.size());
        assertEquals(b.id, list.get(0).id);
        assertEquals(a.id, list.get(1).id);
        assertFalse(list.get(0).preview.isEmpty());
    }

    @Test
    public void latest_returnsMostRecent() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        Session a = makeSession();
        store.save(a);
        Session loaded = store.latest();
        assertEquals(a.id, loaded.id);
        assertEquals(5, loaded.messages.size());
    }

    /** T4：会话级 cwd 随会话 JSON 持久化（恢复时工作区跟随） */
    @Test
    public void sessionCwdSerialized() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        s.cwd = "/tmp/some/dir";
        store.save(s);
        Session loaded = store.load(s.id);
        assertEquals("/tmp/some/dir", loaded.cwd);
    }

    /** Task 6：/delete 删除会话文件后 load 抛 IOException */
    @Test
    public void deleteRemovesSession() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("sessions");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        assertNotNull(store.load(s.id));
        store.delete(s.id);
        assertFalse(Files.exists(dir.resolve(s.id + ".json")));
        try {
            store.load(s.id);
            fail("应抛 IOException");
        } catch (IOException expected) { }
    }

    /** Task 6：删除不存在的会话静默成功（不抛异常） */
    @Test
    public void deleteMissingIdSilent() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions"));
        store.delete("不存在的会话id");
    }

    /** 挂起补充队列 + supplement 标识消息随会话落盘往返（重启不丢） */
    @Test
    public void saveLoad_pendingSupplementsRoundTrip() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions2"));
        Session s = makeSession();
        s.messages.add(Message.userSupplement("已注入的补充"));
        s.pendingSupplements.add("补充A");
        s.pendingSupplements.add("补充B");
        store.save(s);

        Session loaded = store.load(s.id);
        assertEquals(2, loaded.pendingSupplements.size());
        assertEquals("补充A", loaded.pendingSupplements.get(0));
        assertEquals("补充B", loaded.pendingSupplements.get(1));
        Message last = loaded.messages.get(loaded.messages.size() - 1);
        assertTrue("supplement 标识随消息落盘", last.supplement);
        assertEquals("已注入的补充", last.content);
    }

    /** 2026-12-24：会话 UUID / 子代理持久序号随会话落盘；新会话生成合法 UUID 且互不相同；
     *  regenerateId（/new 复用实例）重新生成 UUID 并把子代理编号归 0 */
    @Test
    public void sessionUuidAndSubAgentSeq_arePersistedAndRegenerated() throws Exception {
        SessionStore store = new SessionStore(tmp.getRoot().toPath().resolve("sessions-uuid"));
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        assertTrue("新会话 sessionUuid 应为标准 UUID",
                s.sessionUuid != null && s.sessionUuid.matches(
                        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        assertEquals(0, s.subAgentSeq);
        s.subAgentSeq = 3;
        store.save(s);

        Session loaded = store.load(s.id);
        assertEquals("sessionUuid 必须随会话 JSON 持久化（重启不变）", s.sessionUuid, loaded.sessionUuid);
        assertEquals("子代理持久序号必须随会话 JSON 持久化（重启续编）", 3, loaded.subAgentSeq);

        String oldUuid = s.sessionUuid;
        s.regenerateId();
        assertNotEquals("regenerateId 必须生成新会话 UUID", oldUuid, s.sessionUuid);
        assertEquals("新会话子代理编号从 1 起", 0, s.subAgentSeq);
        assertNotEquals("不同新会话 UUID 不同",
                Session.create(tmp.getRoot().getPath(), "m").sessionUuid,
                Session.create(tmp.getRoot().getPath(), "m").sessionUuid);
    }

    /** 2026-12-24：旧会话 JSON 无新字段 → 加载为 null/0（不补生成、不迁移；旧会话不带 session-id 头） */
    @Test
    public void oldSessionWithoutUuid_loadsNullAndZero() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("sessions-old");
        Files.createDirectories(dir);
        Files.write(dir.resolve("old.json"),
                "{\"id\":\"old\",\"createdAt\":\"old\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8));
        Session loaded = new SessionStore(dir).load("old");
        assertNull("旧会话没有 sessionUuid 就保持 null", loaded.sessionUuid);
        assertEquals(0, loaded.subAgentSeq);
    }

    @Test
    public void incrementalSave_appendsJournalAndReplaysMessages() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        Path snapshot = dir.resolve(s.id + ".json");
        Path journal = dir.resolve(s.id + ".jsonl");
        String baseJson = new String(Files.readAllBytes(snapshot), StandardCharsets.UTF_8);
        assertFalse("首次保存为纯快照，尚无日志", Files.exists(journal));

        s.messages.add(Message.user("只追加的新消息"));
        store.save(s);
        assertTrue("第二次保存应产生 JSONL", Files.exists(journal));
        assertEquals("追加不得重写整份快照", baseJson,
                new String(Files.readAllBytes(snapshot), StandardCharsets.UTF_8));
        Session loaded = store.load(s.id);
        assertEquals(6, loaded.messages.size());
        assertEquals("只追加的新消息", loaded.messages.get(5).content);
        assertEquals(s.persistRevision, loaded.persistRevision);
    }

    @Test
    public void incrementalSave_appendsMetadataWithoutMessages() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-meta");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        String baseJson = new String(Files.readAllBytes(dir.resolve(s.id + ".json")), StandardCharsets.UTF_8);
        s.title = "只改标题";
        s.pinned = true;
        s.lastActivityAt = 123456789L;
        store.save(s);
        assertEquals(baseJson, new String(Files.readAllBytes(dir.resolve(s.id + ".json")), StandardCharsets.UTF_8));
        Session loaded = store.load(s.id);
        assertEquals("只改标题", loaded.title);
        assertTrue(loaded.pinned);
        assertEquals(123456789L, loaded.lastActivityAt);
        assertEquals(5, loaded.messages.size());
    }

    @Test
    public void tornJournalTail_isIgnoredWhileCompleteRecordsRemain() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-torn");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        s.messages.add(Message.user("第一条完整增量"));
        store.save(s);
        s.messages.add(Message.user("第二条完整增量"));
        store.save(s);
        Path journal = dir.resolve(s.id + ".jsonl");
        Files.write(journal, "{\"_type\":\"delta\",\"persistRevision\":99,\"messages\":[".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Session loaded = store.load(s.id);
        assertEquals(7, loaded.messages.size());
        assertEquals("第二条完整增量", loaded.messages.get(6).content);
    }

    @Test
    public void nonAppendChange_fallsBackToFullSnapshot() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-replace");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        s.messages.add(Message.user("将被压缩移除"));
        store.save(s);
        assertTrue(Files.exists(dir.resolve(s.id + ".jsonl")));
        s.messages.remove(s.messages.size() - 1);
        s.messages.add(Message.user("压缩后的新历史"));
        store.save(s);
        assertFalse("前缀变化必须重写快照并清空旧日志", Files.exists(dir.resolve(s.id + ".jsonl")));
        Session loaded = store.load(s.id);
        assertEquals(s.messages.size(), loaded.messages.size());
        assertEquals("压缩后的新历史", loaded.messages.get(loaded.messages.size() - 1).content);
    }

    @Test
    public void incrementalSave_snapshotsPeriodically() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-compact");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        for (int i = 0; i <= SessionStore.SNAPSHOT_EVERY; i++) {
            s.messages.add(Message.user("第" + i + "条"));
            store.save(s);
        }
        assertFalse("达到周期后应重写快照并清理日志", Files.exists(dir.resolve(s.id + ".jsonl")));
        Session loaded = store.load(s.id);
        assertEquals(5 + SessionStore.SNAPSHOT_EVERY + 1, loaded.messages.size());
        assertEquals("第" + SessionStore.SNAPSHOT_EVERY + "条",
                loaded.messages.get(loaded.messages.size() - 1).content);
    }

    @Test
    public void incrementalImages_areExternalizedAndHydratedAfterReplay() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-images");
        SessionStore store = new SessionStore(dir);
        Session s = Session.create(tmp.getRoot().getPath(), "vision");
        com.minion.core.llm.ImagePart ip = new com.minion.core.llm.ImagePart();
        ip.mime = "image/png";
        ip.name = "dot.png";
        ip.base64 = java.util.Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4, 5});
        s.messages.add(Message.userWithImages("先存图片", Collections.singletonList(ip)));
        store.save(s);
        s.messages.add(Message.user("再追加普通消息"));
        store.save(s);
        String journal = new String(Files.readAllBytes(dir.resolve(s.id + ".jsonl")), StandardCharsets.UTF_8);
        assertFalse("JSONL 不应包含内联 base64", journal.contains(ip.base64));
        Session loaded = store.load(s.id);
        assertEquals(2, loaded.messages.size());
        assertEquals(ip.base64, loaded.messages.get(0).images.get(0).base64);
        assertEquals(ip.asset, loaded.messages.get(0).images.get(0).asset);
    }

    @Test
    public void delete_removesJournalToo() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("incremental-delete");
        SessionStore store = new SessionStore(dir);
        Session s = makeSession();
        store.save(s);
        s.messages.add(Message.user("增量"));
        store.save(s);
        assertTrue(Files.exists(dir.resolve(s.id + ".jsonl")));
        store.delete(s.id);
        assertFalse(Files.exists(dir.resolve(s.id + ".jsonl")));
    }
}
