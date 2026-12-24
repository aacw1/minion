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
}
