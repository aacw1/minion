package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.Session;
import com.minion.core.agent.TodoList;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.mcp.FakeMcpServer;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** SessionManager 纯逻辑测试：会话 CRUD、工作空间切换、标题回调（无 JavaFX/网络） */
public class SessionManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    /** load 后显式建 default（组件不再自动建默认空间） */
    private WorkspaceManager wsWithDefault(Path jar) throws IOException {
        WorkspaceManager ws = WorkspaceManager.load(jar);
        assertTrue(ws.add("default", jar.toString(), null, null));
        return ws;
    }

    private SessionManager newManager() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar); // 默认值资源生成外部配置
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        return new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
    }

    /** 新建会话：无标题 → titlePending */
    @Test
    public void createSession_titlePendingUntilSend() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        assertTrue(h.titlePending);
        assertNull(h.title);
        assertEquals(1, m.sessions().size());
    }

    /** 删除会话：从列表移除 */
    @Test
    public void deleteSession_removesFromList() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.deleteSession(h);
        assertEquals(0, m.sessions().size());
    }

    /** 重命名：标题更新 + 回调通知 */
    @Test
    public void renameSession_notifiesListener() throws Exception {
        SessionManager m = newManager();
        final List<String> titles = new ArrayList<String>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { titles.add(h.title); }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        SessionHandle h = m.createSession(null);
        m.renameSession(h, "修复登录");
        assertEquals("修复登录", h.title);
        assertEquals("修复登录", titles.get(titles.size() - 1));
    }

    /** 工作空间切换：当前工作空间变化，会话列表按空间隔离 */
    @Test
    public void switchWorkspace_changesContext() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        assertEquals(1, m.sessions().size());
        m.switchWorkspace("projB");
        assertEquals(0, m.sessions().size()); // 每个工作空间独立会话集
        assertEquals("projB", m.workspaces().currentName());
    }

    /** 激活会话：当前会话切换 */
    @Test
    public void activateSession_flipsCurrent() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> activated = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { activated.add(h); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        m.activateSession(h1);
        m.activateSession(h2);
        assertEquals(2, activated.size());
        assertEquals(h2, m.currentSession());
    }

    /** 压缩/重试状态存于会话句柄（会话级）：非激活期间切回可按句柄恢复，绝不串到另一会话 */
    @Test
    public void compressingAndRetryState_areSessionScoped() throws Exception {
        SessionManager m = newManager();
        SessionHandle a = m.createSession(null);
        SessionHandle b = m.createSession(null);

        a.controller.onCompressingChanged(true);
        a.controller.onRetryProgress(RetryProgress.of(2, 500, "{\"e\":1}"));

        assertTrue(a.compressing);
        assertEquals(2, a.retryProgress.attempt);
        assertEquals("{\"e\":1}", a.retryProgress.body);
        assertFalse(b.compressing);                         // B 不被 A 的压缩态污染
        assertEquals(0, b.retryProgress.attempt);           // B 不被 A 的重试态污染

        a.controller.onCompressingChanged(false);
        a.controller.onRetryProgress(RetryProgress.none());
        assertFalse(a.compressing);
        assertEquals(0, a.retryProgress.attempt);
    }

    /** 会话文件位于 jarDir/session/<工作空间名>/ 下 */
    @Test
    public void sessionFilesInWorkspaceDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path f = WorkspaceManager.sessionDirFor(jar, ws.currentName()).resolve(h.id + ".json");
        assertTrue(Files.exists(f));
    }

    /** 启动恢复历史会话：落盘会话进入列表，标题回填且非 titlePending */
    @Test
    public void restore_loadsSessionsFromStore() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        // 预写一个会话文件（模拟上次运行落盘）
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w").getPath(), "deepseek-v4-flash");
        s.title = "已保存的会话";
        s.messages.add(Message.user("你好"));
        new SessionStore(dir).save(s);

        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        assertEquals(1, m.sessions().size());
        assertEquals("已保存的会话", m.sessions().get(0).title);
        assertFalse(m.sessions().get(0).titlePending);
    }

    /** 延迟恢复：构造期不加载历史（首屏不等待），后台恢复完成后会话出现并通知 UI */
    @Test
    public void deferredRestore_loadsSessionsInBackground() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w").getPath(), "deepseek-v4-flash");
        s.title = "后台恢复的会话";
        s.messages.add(Message.user("你好"));
        new SessionStore(dir).save(s);

        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null, true);
        assertTrue("构造期不得恢复历史会话", m.sessions().isEmpty());

        final CountDownLatch restored = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onSessionsRestored() { restored.countDown(); }
        });
        m.restoreAllSessionsAsync();
        assertTrue("后台恢复未在 10s 内完成", restored.await(10, TimeUnit.SECONDS));
        assertEquals(1, m.sessions().size());
        assertEquals("后台恢复的会话", m.sessions().get(0).title);

        m.restoreAllSessionsAsync(); // 幂等：不重复恢复
        assertEquals(1, m.sessions().size());
    }

    /** 恢复会话：历史消息灌入 EventList（点击即可重放显示；TOOL 结果→TOOL_RESULT） */
    @Test
    public void restore_replaysHistoryIntoEventList() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        Session s = Session.create(".", "deepseek");
        s.title = "历史会话";
        s.messages.add(Message.user("你好"));
        s.messages.add(Message.assistant("你好，我是助手"));
        s.messages.add(Message.toolResult("tc1", "ReadTool", "file content"));
        Path sdir = WorkspaceManager.sessionDirFor(jar, "default");
        Files.createDirectories(sdir);
        new SessionStore(sdir).save(s);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        assertEquals(1, m.sessions().size());
        SessionHandle h = m.sessions().get(0);
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(4, evs.size());
        assertEquals(EventList.Kind.USER_MESSAGE, evs.get(0).kind);
        assertEquals(EventList.Kind.CONTENT, evs.get(1).kind);
        assertEquals("有正文且无工具调用的 assistant = 最终回答，追加界面标记",
                EventList.Kind.ANSWER_FINAL, evs.get(2).kind);
        assertEquals(EventList.Kind.TOOL_RESULT, evs.get(3).kind);
        assertEquals("ReadTool", evs.get(3).text);
    }

    /** 删除会话：会话文件同步删除（防重启后 restore 复活） */
    @Test
    public void deleteSession_removesSessionFile() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path f = WorkspaceManager.sessionDirFor(jar, ws.currentName()).resolve(h.id + ".json");
        assertTrue(Files.exists(f));
        m.deleteSession(h);
        assertFalse(Files.exists(f));
    }

    /** 删除会话：其临时目录（jarDir/.session/tmp/<id>/）一并删除 */
    @Test
    public void deleteSession_removesTmpDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path tmpDir = jar.resolve(".session").resolve("tmp").resolve(h.id);
        Files.createDirectories(tmpDir);
        Files.write(tmpDir.resolve("bash-1.txt"), "x".getBytes(StandardCharsets.UTF_8));
        assertTrue(Files.exists(tmpDir));
        m.deleteSession(h);
        assertFalse("临时目录应随会话删除: " + tmpDir, Files.exists(tmpDir));
    }

    /** 新建工作空间：配置落盘 + 会话上下文可建 */
    @Test
    public void addWorkspace_buildsContext() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.addWorkspace("projX", tmp.newFolder("x").getPath(), "", null);
        m.switchWorkspace("projX");
        SessionHandle h = m.createSession(null);
        assertEquals(1, m.sessions().size());
        assertEquals("projX", m.workspaces().currentName());
    }

    /** 删除工作空间：配置删除 + 会话目录删除 + 当前空间回落 */
    @Test
    public void deleteWorkspace_removesConfigAndDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        Path sessionDir = WorkspaceManager.sessionDirFor(jar, "projA");
        assertTrue(Files.exists(sessionDir));
        Path tmpDir = jar.resolve(".session").resolve("tmp").resolve(h.id);
        Files.createDirectories(tmpDir);
        Files.write(tmpDir.resolve("bash-1.txt"), "x".getBytes(StandardCharsets.UTF_8));

        m.deleteWorkspace("projA");
        assertNull(ws.get("projA"));
        assertFalse(Files.exists(sessionDir));
        assertFalse("工作空间删除后其会话临时目录应清理: " + tmpDir, Files.exists(tmpDir));
        assertNotEquals("projA", m.workspaces().currentName());
        assertEquals(0, m.sessions().size());
    }

    /** 重命名工作空间：配置迁移 + 会话目录迁移 + 会话上下文随新名 */
    @Test
    public void renameWorkspace_migratesSessionDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("default");
        m.createSession(null);
        Path oldDir = WorkspaceManager.sessionDirFor(jar, "default");
        assertTrue(Files.exists(oldDir));

        m.renameWorkspace("default", "主空间");
        assertNull(ws.get("default"));
        assertNotNull(ws.get("主空间"));
        assertFalse(Files.exists(oldDir));
        assertTrue(Files.exists(WorkspaceManager.sessionDirFor(jar, "主空间")));
        assertEquals("主空间", m.workspaces().currentName());
    }

    /** 重命名工作空间后会话 workspaceName 同步：activateSession 守卫「非当前空间不激活」不再拒绝，send/persist 按新名查 ctx 可用 */
    @Test
    public void renameWorkspace_syncsSessionWorkspaceName() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("default");
        SessionHandle h = m.createSession(null);
        assertEquals("default", h.workspaceName);

        m.renameWorkspace("default", "主空间");

        assertEquals("主空间", h.workspaceName); // 会话归属随新名（防激活/发送/落盘按旧名查 ctx 落空）
        m.activateSession(h); // 页签点击路径：不再被当前空间守卫拒绝
        assertEquals(h, m.currentSession());
    }

    /** 修改工作空间：workDir 热更新到运行中会话共享的 workspace 实例（无需重启） */
    @Test
    public void updateWorkspace_hotUpdatesWorkDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.createSession(null);
        String oldDir = m.currentWorkspaceDir();
        String newDir = tmp.newFolder("new-root").getPath();

        m.updateWorkspace("default", newDir, "", null);

        assertEquals(newDir, m.currentWorkspaceDir()); // 共享 workspace 实例已换根
        assertNotEquals(oldDir, m.currentWorkspaceDir());
    }

    /** 删除带运行中会话的工作空间：先终止等退出完成再删目录，退出落盘不复活目录（评审 I-1 回归） */
    @Test
    public void deleteWorkspace_runningSession_noDirResurrection() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA"); // 先切换再注册 listener：只捕获删除触发的通知
        final CountDownLatch wsChanged = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { wsChanged.countDown(); }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        final SessionHandle h = m.createSession(null);
        final Path sessionDir = WorkspaceManager.sessionDirFor(jar, "projA");
        final Path sessionFile = sessionDir.resolve(h.id + ".json");
        final CountDownLatch fakePersistDone = new CountDownLatch(1);
        assertTrue(Files.exists(sessionDir));
        // 模拟运行中会话：AgentLoop 退出路径无条件落盘（persistSession → createDirectories+写文件），
        // 且中断不阻断落盘——旧实现先删目录再终止，落盘必然在目录删除后复活它
        h.running = true;
        h.pool.submit(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(200); } catch (InterruptedException e) { /* 落盘不因中断取消 */ }
                try {
                    Files.createDirectories(sessionDir);
                    Files.write(sessionFile, "{\"resurrect\":true}".getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    fail("模拟退出落盘失败: " + e.getMessage());
                } finally {
                    fakePersistDone.countDown(); // 复活尝试已发生，断言目录前必须等它
                }
            }
        });
        assertTrue(m.deleteWorkspace("projA")); // 有运行中会话：后台终止+删除，不阻塞调用线程
        assertTrue("等待复活尝试完成超时", fakePersistDone.await(5, TimeUnit.SECONDS));
        assertTrue("等待后台终止+删除完成超时", wsChanged.await(5, TimeUnit.SECONDS));
        assertNull(ws.get("projA"));
        assertFalse("会话目录被退出落盘复活", Files.exists(sessionDir));
        assertNotEquals("projA", m.workspaces().currentName());
        assertEquals(0, m.sessions().size());
    }

    /** 资源释放：shutdown 关闭全部会话的 LLM 客户端（okhttp 残留修复） */
    @Test
    public void shutdown_closesAllSessionLlms() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        m.createSession(null);
        m.createSession(null);
        assertEquals(2, m.created.size());

        m.shutdown();

        for (FakeLlmClient llm : m.created) {
            assertEquals("shutdown 后会话 LLM 应被关闭", 1, llm.closeCount);
        }
    }

    /** 资源释放：删除会话关闭其 LLM 客户端 */
    @Test
    public void deleteSession_closesItsLlm() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        assertEquals(0, llm.closeCount);

        m.deleteSession(h);

        assertEquals("删除会话后其 LLM 应被关闭", 1, llm.closeCount);
    }

    /** 资源释放：删除工作空间关闭其全部会话的 LLM 客户端 */
    @Test
    public void deleteWorkspace_closesSessionLlms() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        m.switchWorkspace("projA");
        m.createSession(null);
        m.createSession(null);
        assertEquals(2, m.created.size());

        assertTrue(m.deleteWorkspace("projA"));

        for (FakeLlmClient llm : m.created) {
            assertEquals("删除工作空间后其会话 LLM 应被关闭", 1, llm.closeCount);
        }
    }

    /** 需求 8：send 后标题为本地截取的前 20 字（不再走 LLM 摘要） */
    @Test
    public void send_setsLocalTitleSynchronously() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        assertTrue(h.titlePending);
        final CountDownLatch titleSet = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { titleSet.countDown(); }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { } // FakeLlmClient 无脚本 turn 会抛异常，走 onError，忽略
        });
        String longText = "帮我修复登录问题需要修改三个文件的位置和配置";
        m.send(h, longText);
        assertTrue("标题回调超时", titleSet.await(5, TimeUnit.SECONDS));
        assertFalse(h.titlePending);
        assertTrue(h.title.length() <= TitleGenerator.MAX_TITLE_LEN);
        assertEquals(longText.substring(0, 5), h.title.substring(0, 5));
    }

    /** 需求 13：模型变更 propagate——全部会话换新客户端，旧客户端登记待回收不立即 close，删除时全关 */
    @Test
    public void applyModelChanged_replacesLlmAndRetiresOld() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        FakeLlmClient old1 = m.created.get(0);
        FakeLlmClient old2 = m.created.get(1);

        m.applyModelChanged();

        assertEquals(4, m.created.size()); // 两个会话各新建一个
        assertNotSame(old1, h1.llm);
        assertNotSame(old2, h2.llm);
        assertEquals(0, old1.closeCount); // 旧客户端不立即 close（可能 in-flight）
        assertEquals(0, old2.closeCount);

        FakeLlmClient fresh1 = m.created.get(2); // 换模型后 h1 的新裸客户端（h1.llm 是它的 scoped 包装）
        assertEquals(0, fresh1.closeCount);
        m.deleteSession(h1); // 删除：当前（经 scoped 包装委托）+ 待回收全部关闭
        assertEquals(1, old1.closeCount);
        assertEquals(1, fresh1.closeCount);
    }

    /** 行为锁：换模型后跑完一轮（running→false），空闲回收路径关闭旧客户端（防回归——删除 closeRetired 调用会漏关 okhttp） */
    @Test
    public void turnCompletion_reclaimsRetiredLlm() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient old1 = m.created.get(0);

        m.applyModelChanged(); // 换模型：旧客户端登记待回收，新客户端接管
        FakeLlmClient fresh = m.created.get(1); // 新裸客户端（h.llm 是其 scoped 包装）
        addFinishTurn(fresh, "完成"); // 无脚本时 FakeLlmClient 取 turns.get(-1) 越界，须先出牌
        assertEquals(0, old1.closeCount); // 换模型不立即关闭（可能 in-flight）

        final CountDownLatch idle = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (!running) idle.countDown();
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        m.send(h, "继续");
        assertTrue("等待会话空闲超时", idle.await(5, TimeUnit.SECONDS));
        assertFalse(h.running);
        assertEquals("空闲回收：换模型遗留的旧客户端应被关闭", 1, old1.closeCount);
        assertEquals(0, fresh.closeCount); // 当前客户端仍在使用，不得关闭
    }

    /** 停止语义：stop() 先置位 stopRequested 再通知（GUI「正在停止...」不早于置位点亮），仅 running 时生效 */
    @Test
    public void stop_setsRequestedAndNotifiesBeforeInterrupt() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        final List<Boolean> stopFlagAtNotify = new ArrayList<Boolean>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onSessionStopping(SessionHandle h) {
                stopFlagAtNotify.add(h.stopRequested); // 通知那一刻的停止态快照
            }
        });
        SessionHandle h = m.createSession(null);
        h.running = true; // 模拟运行中（不经 send：避免工作线程抢改 running）

        m.stop(h);

        assertEquals("onSessionStopping 必须通知一次", 1, stopFlagAtNotify.size());
        assertEquals("通知时 stopRequested 必须已为 true（GUI 据此显示「正在停止...」）",
                Boolean.TRUE, stopFlagAtNotify.get(0));
        assertTrue(h.stopRequested);

        h.running = false; // 空闲时 stop() 不置位（语义不变）
        h.stopRequested = false;
        m.stop(h);
        assertEquals("空闲会话不得再通知", 1, stopFlagAtNotify.size());
        assertFalse(h.stopRequested);
    }

    /** 回合开始清脏：上一回合 stop()/收尾竞态残留的 stopRequested 不得污染新回合指示器 */
    @Test
    public void send_clearsStaleStopRequested() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "完成");
        final List<Boolean> staleAtTurnStart = new ArrayList<Boolean>(); // running=true 通知时的停止态快照
        final CountDownLatch idle = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (running) staleAtTurnStart.add(h.stopRequested);
                else idle.countDown();
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        h.stopRequested = true; // 模拟残留：stop() 读到 running 后 worker 已完成收尾并复位，随后 stop() 又置回 true

        m.send(h, "继续");

        assertTrue("等待回合结束超时", idle.await(5, TimeUnit.SECONDS));
        assertEquals("running=true 通知应发生一次", 1, staleAtTurnStart.size());
        assertFalse("回合开始必须清除残留停止态（否则整轮显示「正在停止...」且轮换文案停摆）",
                staleAtTurnStart.get(0));
        assertFalse(h.running);
        assertFalse("回合结束同样复位", h.stopRequested);
    }

    /** 已用时起点会话级（2026-12-25）：回合开始先写 runStartedAt 再置 running；激活切换不改写；
     *  另一会话保持 0；回合结束保留上一轮起点，下一回合开始更新为新时刻（切回按起点续计不归零）。 */
    @Test
    public void runStartedAt_isSessionScoped_andUpdatedPerRun() throws Exception {
        Path jar = tmp.newFolder("jar-run-start").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models) {
            @Override public LlmClient newLlm(ModelConfig mc) {
                FakeLlmClient f = new FakeLlmClient() {
                    @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                                     StreamHandler handler, String sessionId)
                            throws LlmException {
                        entered.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        super.streamChat(messages, tools, handler, sessionId);
                    }
                };
                created.add(f);
                return f;
            }
        };
        SessionHandle a = m.createSession(null);
        SessionHandle b = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "完成");
        addFinishTurn(llm, "完成第二轮");
        final List<Long> startsAtNotify = new ArrayList<Long>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (h == a && running) startsAtNotify.add(h.runStartedAt);
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });

        long before = System.currentTimeMillis();
        m.send(a, "开始");
        assertTrue("等待进入模型调用超时", entered.await(5, TimeUnit.SECONDS));
        assertTrue(a.running);
        long firstStart = a.runStartedAt;
        assertTrue("回合开始应写入本轮起点", firstStart >= before && firstStart <= System.currentTimeMillis());
        assertEquals("running=true 通知时起点已就绪（先写起点再置 running）",
                Long.valueOf(firstStart), startsAtNotify.get(0));
        assertEquals("另一会话不带 A 的起点", 0L, b.runStartedAt);

        m.activateSession(b);
        m.activateSession(a);
        assertEquals("激活切换不改写运行起点", firstStart, a.runStartedAt);
        assertEquals("切换后另一会话仍无起点", 0L, b.runStartedAt);

        release.countDown();
        awaitRequests(a, llm, 1);
        assertFalse(a.running);
        assertEquals("回合结束保留上一轮起点（下一次开始覆盖）", firstStart, a.runStartedAt);

        Thread.sleep(5); // 保证第二轮起点严格晚于第一轮
        long beforeSecond = System.currentTimeMillis();
        m.send(a, "第二轮");
        awaitRequests(a, llm, 2);
        assertEquals("running=true 通知两次", 2, startsAtNotify.size());
        long secondStart = startsAtNotify.get(1);
        assertTrue("新一轮起点必须更新（新回合重新计时）", secondStart >= beforeSecond && secondStart > firstStart);
        assertEquals("句柄上的起点与通知时一致", secondStart, a.runStartedAt);
        assertEquals("B 仍保持 0", 0L, b.runStartedAt);
    }

    /** 工作空间排序转发：顺序变化可查；不发通知（拖拽排序不清空右侧） */
    @Test
    public void moveWorkspace_reordersWithoutNotify() throws Exception {
        SessionManager m = newManager();
        // 项目路径必须是已存在文件夹（core 校验），用真实临时目录
        m.addWorkspace("projA", tmp.newFolder("projA-workdir").getAbsolutePath(), "", null);
        final int[] notified = new int[] { 0 };
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { notified[0]++; }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        assertTrue(m.moveWorkspace("projA", 0));
        assertEquals("projA", m.workspaces().list().get(0).workSpaceName);
        assertEquals(0, notified[0]); // 不触发 onWorkspaceChanged
        assertFalse(m.moveWorkspace("nope", 0));
    }

    /** 补充：入挂起队列 + 发 USER_SUPPLEMENT 事件（不触网，真实 SessionManager 即可） */
    @Test
    public void sendSupplement_queuesAndEmitsEvent() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.sendSupplement(h, "补充内容");
        assertEquals(1, h.session.pendingSupplements.size());
        assertEquals("补充内容", h.session.pendingSupplements.get(0));
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(1, evs.size());
        assertEquals(EventList.Kind.USER_SUPPLEMENT, evs.get(0).kind);
    }

    /** 本地斜杠命令也属于用户的新输入：已完成任务清单应收起（不进入 LLM 回合也要处理）。 */
    @Test
    public void localCommand_dismissesCompletedTodos() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        h.session.todos.replace(java.util.Collections.singletonList(
                new TodoList.TodoItem("A", true)));
        m.dispatchCommand(h, "/help");
        assertTrue(h.session.todos.isDismissed());
    }

    /** 带图发送：入历史 user 消息 images 保留（FakeLlmClient 单回合；SpyManager 模式同 sendAnswer 测试） */
    @Test
    public void send_withImages_keepsImagesInMessage() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "看到了");
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        final CountDownLatch idle = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (!running) idle.countDown();
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        m.send(h, "看这张图", java.util.Collections.singletonList(img));
        assertTrue("等待会话空闲超时", idle.await(5, TimeUnit.SECONDS));
        // 最后一条 user 消息带图（其后为 assistant 回复）
        Message last = null;
        for (int i = h.session.messages.size() - 1; i >= 0; i--) {
            if (h.session.messages.get(i).role == Message.Role.USER) {
                last = h.session.messages.get(i);
                break;
            }
        }
        assertNotNull(last);
        assertEquals("看这张图", last.content);
        assertEquals(1, last.images.size());
    }

    /** 带图补充：挂起队列 + 事件文本带图片占位 */
    @Test
    public void sendSupplement_withImages_queuesAndEmitsPlaceholder() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        m.sendSupplement(h, "补充内容", java.util.Collections.singletonList(img));
        assertEquals(1, h.session.pendingSupplements.size());
        assertEquals(1, h.session.pendingSupplementImages.size());
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(1, evs.size());
        assertEquals(EventList.Kind.USER_SUPPLEMENT, evs.get(0).kind);
        assertEquals("图片：截图.png 补充内容", evs.get(0).text);
    }

    /** AskUserQuestion 挂起 → sendAnswer → 回答入历史继续本轮；ask 状态通知与复位 */
    @Test
    public void sendAnswer_resumesAskUserAndResetsState() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        final List<Boolean> askStates = new ArrayList<Boolean>();
        final CountDownLatch askStarted = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onSessionAskChanged(SessionHandle h, boolean asking, String question) {
                if (asking) { askStates.add(true); askStarted.countDown(); }
                else askStates.add(false);
            }
        });
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        com.minion.core.llm.ToolCall q = new com.minion.core.llm.ToolCall();
        q.id = "q1";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个？\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(q), null);
        addFinishTurn(llm, "按你的选择执行");
        m.send(h, "帮我选一下");
        assertTrue("AskUserQuestion 未挂起", askStarted.await(5, TimeUnit.SECONDS));
        assertTrue(h.askPending);
        assertEquals("选哪个？", h.askQuestion);
        m.sendAnswer(h, "方案B");
        long deadline = System.currentTimeMillis() + 5000;
        while (h.running && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse(h.running);
        assertFalse(h.askPending);
        // 回答作为 TOOL 消息入历史并继续本轮
        Message answer = h.session.messages.get(2);
        assertEquals(Message.Role.TOOL, answer.role);
        assertTrue(answer.content.contains("方案B"));
        assertEquals("按你的选择执行", h.session.messages.get(3).content);
    }

    /** 关闭软件时提问挂起：重启恢复后保留提问记录并进入回答模式；回答后补 TOOL 结果继续本轮。
     *  回归保护：旧实现 scrubHalfTurn 会把未回答提问的 toolCalls 一并剥离，重启后问题与记录全部消失 */
    @Test
    public void restore_pendingAsk_answerResumesAndPairsToolResult() throws Exception {
        Path jar = tmp.newFolder("jar-pending-ask").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w-ask").getPath(), "deepseek-v4-flash");
        s.title = "等待回答的会话";
        s.messages.add(Message.user("帮我选一下"));
        Message assistant = Message.assistant(null);
        com.minion.core.llm.ToolCall q = new com.minion.core.llm.ToolCall();
        q.id = "q1";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个？\"}";
        assistant.toolCalls = new ArrayList<com.minion.core.llm.ToolCall>();
        assistant.toolCalls.add(q);
        s.messages.add(assistant);
        new SessionStore(dir).save(s);

        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, ModelManager.load(jar), true);
        final CountDownLatch restoredLatch = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("恢复出错: " + message); }
            @Override public void onSessionsRestored() { restoredLatch.countDown(); }
        });
        m.restoreAllSessionsAsync();
        assertTrue("后台恢复未完成", restoredLatch.await(10, TimeUnit.SECONDS));
        assertEquals(1, m.sessions().size());
        SessionHandle h = m.sessions().get(0);
        // 提问记录保留在历史（未被半轮清洗剥离）
        Message restored = h.session.messages.get(1);
        assertEquals(1, restored.toolCalls.size());
        assertEquals("q1", restored.toolCalls.get(0).id);
        // 回答模式已恢复，输入框可直接作答
        assertTrue("恢复的提问应进入回答模式", h.askPending);
        assertEquals("选哪个？", h.askQuestion);
        // 消息区重演提问段（TOOL_CALL），记录可见
        boolean askEvent = false;
        for (EventList.Ev e : h.controller.eventList().snapshot()) {
            if (e.kind == EventList.Kind.TOOL_CALL && "AskUserQuestion".equals(e.text)) askEvent = true;
        }
        assertTrue("恢复事件流应包含提问记录", askEvent);

        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "按方案B执行");
        m.sendAnswer(h, "方案B");
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (!h.running && h.session.messages.size() >= 4) break;
            Thread.sleep(10);
        }
        assertFalse("续跑结束应复位运行态", h.running);
        assertFalse("回答后复位回答模式", h.askPending);
        assertEquals(4, h.session.messages.size());
        Message answer = h.session.messages.get(2);
        assertEquals(Message.Role.TOOL, answer.role);
        assertEquals("q1", answer.toolCallId);
        assertEquals("方案B", answer.content);
        assertEquals("按方案B执行", h.session.messages.get(3).content);
        // 续跑请求：user 后紧跟 assistant(tool_calls) 与配对 TOOL 消息（API 契约）
        List<Message> req = llm.requests.get(0).messages;
        assertEquals(Message.Role.USER, req.get(req.size() - 3).role);
        assertEquals(Message.Role.ASSISTANT, req.get(req.size() - 2).role);
        assertEquals("q1", req.get(req.size() - 2).toolCalls.get(0).id);
        assertEquals(Message.Role.TOOL, req.get(req.size() - 1).role);
        assertEquals("q1", req.get(req.size() - 1).toolCallId);
    }

    /** 端到端：提问挂起时关闭软件 → 会话文件保留提问 → 下次启动进入回答模式。
     *  覆盖 SessionManager.shutdown 的 beginShutdown 前置位 + 等会话线程落盘。 */
    @Test
    public void shutdown_whileAskPending_persistsQuestionForNextStart() throws Exception {
        Path jar = tmp.newFolder("jar-shutdown-ask").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m1 = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m1.createSession(null);
        FakeLlmClient llm = m1.created.get(0);
        com.minion.core.llm.ToolCall q = new com.minion.core.llm.ToolCall();
        q.id = "q9";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"要关闭软件吗？\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(q), null);
        m1.send(h, "先问我");
        long deadline = System.currentTimeMillis() + 5000;
        while (!h.askPending && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertTrue("提问应进入挂起", h.askPending);

        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        // 提前落盘：提问显示时（onAskUserStart 之前已保存）文件里就应已有提问，强杀也不丢
        Session early = new SessionStore(dir).load(h.id);
        Message earlyAssistant = early.messages.get(early.messages.size() - 1);
        assertEquals(Message.Role.ASSISTANT, earlyAssistant.role);
        assertEquals(1, earlyAssistant.toolCalls.size());
        assertEquals("q9", earlyAssistant.toolCalls.get(0).id);

        m1.shutdown(); // 模拟关窗：保留提问并等轮末落盘

        Session saved = new SessionStore(dir).load(h.id);
        Message assistant = saved.messages.get(saved.messages.size() - 1);
        assertEquals(Message.Role.ASSISTANT, assistant.role);
        assertEquals(1, assistant.toolCalls.size());
        assertEquals("q9", assistant.toolCalls.get(0).id);

        SpyManager m2 = new SpyManager(FAKE_UI, config, jar, ws, models, true);
        final CountDownLatch restoredLatch = new CountDownLatch(1);
        m2.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("恢复出错: " + message); }
            @Override public void onSessionsRestored() { restoredLatch.countDown(); }
        });
        m2.restoreAllSessionsAsync();
        assertTrue("后台恢复未完成", restoredLatch.await(10, TimeUnit.SECONDS));
        SessionHandle reopened = m2.sessions().get(0);
        assertTrue("下次启动应进入回答模式", reopened.askPending);
        assertEquals("要关闭软件吗？", reopened.askQuestion);
        assertEquals("q9", reopened.loop.pendingAsk().toolCallIds.get(0));
    }

    /** MCP 接线：启用服务器首次建会话触发异步预连接，连接成功后 MCP 工具注册进会话 registry（下一轮 schemas 可见） */
    @Test
    public void createSession_registersMcpToolsAfterConnect() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        McpStore store = McpStore.load(jar);
        McpServer server = new McpServer();
        server.name = "fake";
        server.transport = "stdio";
        server.command = System.getProperty("java.home") + "/bin/java";
        server.args = new ArrayList<String>();
        server.args.add("-cp");
        server.args.add(System.getProperty("java.class.path"));
        server.args.add(FakeMcpServer.class.getName());
        server.enabled = true;
        store.list().add(server);
        McpManager mcp = new McpManager(store);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, mcp);
        SessionHandle h = m.createSession(null);
        // 连接后台异步：轮询等待 MCP 工具注册进 registry
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline && h.loop.registry().get("fake_tool") == null) {
            Thread.sleep(50);
        }
        assertNotNull("MCP 工具应注册进会话 registry", h.loop.registry().get("fake_tool"));
        assertEquals("fake tool desc", h.loop.registry().get("fake_tool").description());
        mcp.shutdown();
    }

    /** 回归：连接断开后重连（设置页重连/调用自动重建），补注册不能把本服务器全部工具计为
     *  skippedTools —— 否则设置页「N 工具」显示 0 而工具实际可用（注册表未清）。 */
    @Test
    public void reconnectMcp_doesNotPolluteSkippedTools() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        McpStore store = McpStore.load(jar);
        McpServer server = new McpServer();
        server.name = "fake";
        server.transport = "stdio";
        server.command = System.getProperty("java.home") + "/bin/java";
        server.args = new ArrayList<String>();
        server.args.add("-cp");
        server.args.add(System.getProperty("java.class.path"));
        server.args.add(FakeMcpServer.class.getName());
        server.enabled = true;
        store.list().add(server);
        McpManager mcp = new McpManager(store);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, mcp);
        SessionHandle h = m.createSession(null);
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline && h.loop.registry().get("fake_tool") == null) {
            Thread.sleep(50);
        }
        assertNotNull("首次连接后工具应注册", h.loop.registry().get("fake_tool"));

        // 断开 → 重连（模拟设置页重连/工具调用自动重建）：注册表保留旧 McpProxyTool
        mcp.disconnect("fake");
        mcp.ensureConnectedAsync("fake");
        deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline
                && (server.state != McpServer.State.CONNECTED || server.tools.isEmpty())) {
            Thread.sleep(50);
        }
        assertEquals("重连应回到 CONNECTED", McpServer.State.CONNECTED, server.state);
        assertEquals("重连注册不得把本服务器工具计为跳过（设置页显示 0 的根因）",
                0, server.skippedTools);
        assertEquals("显示口径：工具数 = listTools 全量", server.tools.size(), server.tools.size() - server.skippedTools);
        assertNotNull("重连后工具应仍可用", h.loop.registry().get("fake_tool"));
        mcp.shutdown();
    }

    /** 页签关闭语义：deactivateSession 取消激活（currentSession 置空），再次 activate 可重新激活 */
    @Test
    public void deactivateSession_clearsCurrentAndAllowsReactivate() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> activated = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { activated.add(h); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        SessionHandle h = m.createSession(null);
        m.activateSession(h);
        assertEquals(h, m.currentSession());

        m.deactivateSession(h);

        assertNull("取消激活后 currentSession 应置空", m.currentSession());
        m.activateSession(h); // 幂等守卫不再拦截：UI 关闭页签后左侧可重新打开
        assertEquals(h, m.currentSession());
        assertEquals(2, activated.size());
    }

    /** deactivateSession 只取消目标会话：非当前会话调用不误伤 */
    @Test
    public void deactivateSession_nonCurrentNoop() throws Exception {
        SessionManager m = newManager();
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        m.activateSession(h1);

        m.deactivateSession(h2);

        assertEquals(h1, m.currentSession());
    }

    /** deactivateSession 幂等：连续调用无异常、状态不变 */
    @Test
    public void deactivateSession_idempotent() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.activateSession(h);
        m.deactivateSession(h);
        m.deactivateSession(h); // 二次调用不抛异常
        assertNull(m.currentSession());
    }

    /** 删除会话：发 onSessionDeleted 通知（UI 清理页签/缓存） */
    @Test
    public void deleteSession_notifiesDeleted() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> deleted = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onSessionDeleted(SessionHandle h) { deleted.add(h); }
        });
        SessionHandle h = m.createSession(null);
        m.deleteSession(h);
        assertEquals(1, deleted.size());
        assertEquals(h, deleted.get(0));
    }

    /** 删除非当前工作空间：同样发 onSessionDeleted 通知（跨空间死页签清理依赖） */
    @Test
    public void deleteWorkspace_nonCurrent_notifiesDeletedForAll() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        m.switchWorkspace("projB"); // 当前空间切走：projA 会话处于「页签保留」状态
        final List<SessionHandle> deleted = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onSessionDeleted(SessionHandle h) { deleted.add(h); }
        });

        assertTrue(m.deleteWorkspace("projA")); // 非当前空间删除：无 onWorkspaceChanged，须靠通知清页签

        assertEquals(1, deleted.size());
        assertEquals(h, deleted.get(0));
        assertNull(ws.get("projA"));
    }

    /** findSession：跨工作空间按 id 查找（页签点击路径——页签与工作空间无关） */
    @Test
    public void findSession_acrossWorkspaces() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        m.switchWorkspace("default");

        assertNull("查不到应返回 null", m.findSession("不存在"));
        assertEquals(h, m.findSession(h.id)); // 跨空间可查
    }

    /** 压缩状态：会话控制器事件 → Listener.onCompressingChanged（携带会话句柄） */
    @Test
    public void compressingChanged_notifiesListener() throws Exception {
        SessionManager m = newManager();
        final java.util.List<Boolean> got = new java.util.ArrayList<Boolean>();
        final SessionHandle[] gotH = new SessionHandle[1];
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onCompressingChanged(SessionHandle h, boolean compressing) {
                gotH[0] = h;
                got.add(compressing);
            }
        });
        SessionHandle h = m.createSession(null);
        h.controller.onCompressingChanged(true);
        h.controller.onCompressingChanged(false);
        assertSame(h, gotH[0]);
        assertEquals(java.util.Arrays.asList(true, false), got);
    }

    /**
     * 造一个「项目目录」：返回 proj 绝对路径，其下 skills/<skillName>/SKILL.md 是一个技能。
     * 调用方把返回值填进 WorkspaceConfig.workDir，技能目录填 proj+"/skills"（或写相对 ./skills）。
     */
    private String projectWithSkill(String folder, String skillName, String desc) throws Exception {
        java.nio.file.Path proj = tmp.newFolder(folder).toPath();
        java.nio.file.Path dir = proj.resolve("skills").resolve(skillName);
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.write(dir.resolve("SKILL.md"),
                ("---\nname: " + skillName + "\ndescription: " + desc + "\n---\n正文")
                        .getBytes("UTF-8"));
        return proj.toString();
    }

    private static java.util.List<String> namesOf(java.util.List<com.minion.core.skills.Skill> skills) {
        java.util.List<String> out = new ArrayList<String>();
        for (com.minion.core.skills.Skill s : skills) out.add(s.name);
        return out;
    }

    /** 两个空间各配不同项目技能目录：技能快照与系统提示词互不含对方内容（切空间/切会话都不串） */
    @Test
    public void projectSkills_isolatedPerWorkspaceAndSession() throws Exception {
        Path jar = tmp.newFolder("jar-iso").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        String projA = projectWithSkill("projA-iso", "deploy-a", "A 部署");
        String projB = projectWithSkill("projB-iso", "deploy-b", "B 部署");
        assertTrue(ws.add("A", projA, "", projA + java.io.File.separator + "skills"));
        assertTrue(ws.add("B", projB, "", projB + java.io.File.separator + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);

        m.switchWorkspace("A");
        SessionHandle a = m.createSession(null);
        m.switchWorkspace("B");
        SessionHandle b = m.createSession(null);

        assertEquals(java.util.Arrays.asList("deploy-a"), namesOf(a.loop.allSkills()));
        assertEquals(java.util.Arrays.asList("deploy-b"), namesOf(b.loop.allSkills()));
        assertTrue(a.loop.buildSystemPrompt().contains("deploy-a"));
        assertFalse("A 会话提示词不得含 B 空间技能",
                a.loop.buildSystemPrompt().contains("deploy-b"));
        assertFalse("B 会话提示词不得含 A 空间技能",
                b.loop.buildSystemPrompt().contains("deploy-a"));

        // 激活是 GUI 真实路径：先切回对应空间再激活（activateSession 拒绝跨空间激活）
        m.switchWorkspace("A");
        m.activateSession(a);
        assertEquals(java.util.Arrays.asList("deploy-a"), namesOf(m.currentSkills()));
        m.switchWorkspace("B");
        m.activateSession(b);
        assertEquals(java.util.Arrays.asList("deploy-b"), namesOf(m.currentSkills()));
    }

    /** 相对写法 ./skills 在两个空间各自解析（同一份配置文本不共享同一目录） */
    @Test
    public void relativeSkillsDir_resolvesPerWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-rel").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        String projA = projectWithSkill("projA-rel", "rel-a", "A");
        String projB = projectWithSkill("projB-rel", "rel-b", "B");
        assertTrue(ws.add("RA", projA, "", "./skills"));
        assertTrue(ws.add("RB", projB, "", "./skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("RA");
        assertEquals(java.util.Arrays.asList("rel-a"),
                namesOf(m.createSession(null).loop.allSkills()));
        m.switchWorkspace("RB");
        assertEquals(java.util.Arrays.asList("rel-b"),
                namesOf(m.createSession(null).loop.allSkills()));
    }

    /** 改配置只影响新会话：已存在会话保持旧快照（快照语义，不为旧会话做兼容） */
    @Test
    public void updateSkillsDir_affectsOnlyNewSessions() throws Exception {
        Path jar = tmp.newFolder("jar-upd").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        String sep = java.io.File.separator;
        String projOld = projectWithSkill("projU-old", "skill-old", "旧");
        String projNew = projectWithSkill("projU-new", "skill-new", "新");
        assertTrue(ws.add("U", projOld, "", projOld + sep + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("U");
        SessionHandle before = m.createSession(null);
        m.updateWorkspace("U", projNew, "", projNew + sep + "skills");
        assertEquals(java.util.Arrays.asList("skill-old"), namesOf(before.loop.allSkills()));
        assertEquals(java.util.Arrays.asList("skill-new"),
                namesOf(m.createSession(null).loop.allSkills()));
    }

    /** 修复轮 1：无会话时 currentSkills 走空间缓存——补全弹层每次按键不再触发整树扫描；配置变更必须失效缓存 */
    @Test
    public void currentSkills_noSession_invalidatedByUpdateWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-cache").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        String sep = java.io.File.separator;
        String projOld = projectWithSkill("projC-old", "cache-old", "旧");
        String projNew = projectWithSkill("projC-new", "cache-new", "新");
        assertTrue(ws.add("C", projOld, "", projOld + sep + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("C");
        // 无会话：首次读取扫描一次并缓存，连续读取命中缓存且结果一致
        assertEquals(java.util.Arrays.asList("cache-old"), namesOf(m.currentSkills()));
        assertEquals(java.util.Arrays.asList("cache-old"), namesOf(m.currentSkills()));
        // 配置变更必须失效缓存：无会话补全立即反映新目录，而不是旧扫描结果
        m.updateWorkspace("C", projNew, "", projNew + sep + "skills");
        assertEquals(java.util.Arrays.asList("cache-new"), namesOf(m.currentSkills()));
    }

    /** 修复轮 1：恢复会话按空间一次扫描共享快照——同一空间恢复的每个会话都持有正确技能清单 */
    @Test
    public void restoreSessions_shareSnapshotPerWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-res").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        String proj = projectWithSkill("projR", "restore-skill", "恢复");
        assertTrue(ws.add("R", proj, "", proj + java.io.File.separator + "skills"));
        ModelManager models = ModelManager.load(jar);
        SessionManager m1 = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m1.switchWorkspace("R");
        m1.createSession("会话一");
        m1.createSession("会话二");
        m1.shutdown(); // 会话已即时落盘；shutdown 兜底并释放资源
        SessionManager m2 = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m2.switchWorkspace("R");
        List<SessionHandle> restored = m2.sessions();
        assertEquals(2, restored.size());
        for (SessionHandle h : restored) {
            assertEquals("恢复会话的技能快照必须来自该空间的项目技能目录",
                    java.util.Arrays.asList("restore-skill"), namesOf(h.loop.allSkills()));
        }
    }

    /** 等待 llm 记录到 count 个请求且会话回合收尾（send 是异步提交，需轮询） */
    private static void awaitRequests(SessionHandle h, FakeLlmClient llm, int count) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while ((llm.requests.size() < count || h.running) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue("等待请求数 " + count + " 超时（实际 " + llm.requests.size() + "）",
                llm.requests.size() >= count);
        assertFalse("等待回合结束超时", h.running);
    }

    /** 生产工具表默认启用 FinishTask：收尾脚本必须带上有效结束工具（正文 + FinishTask），
     *  否则会被结束协议判为纯正文停轮而自动续跑（测试请求数/通知次数会漂移）。 */
    private static void addFinishTurn(FakeLlmClient llm, String finalText) {
        com.minion.core.llm.ToolCall finish = new com.minion.core.llm.ToolCall();
        finish.id = "finish-" + System.nanoTime();
        finish.name = "FinishTask";
        finish.arguments = "{}";
        llm.addTurnWithContentAndTools(java.util.Collections.singletonList(finish), finalText);
    }

    /** 回退开关：agent.finishProtocol.enabled=false 时生产装配不注册 FinishTask、不注入提示、不自动续跑 */
    @Test
    public void finishProtocolDisabled_fallsBackToOldPlainTextBehavior() throws Exception {
        Path jar = tmp.newFolder("jar-finish-off").toPath();
        Config config = Config.load(jar);
        assertTrue(config.set("agent.finishProtocol.enabled", "false"));
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        llm.addTurn("旧行为完成");
        m.send(h, "继续");
        awaitRequests(h, llm, 1);
        assertEquals("关闭协议后纯正文一次请求即结束", 1, llm.requests.size());
        assertEquals(2, h.session.messages.size());
        String system = llm.requests.get(0).messages.get(0).content;
        assertFalse("关闭后系统提示不得再出现 FinishTask: " + system, system.contains("FinishTask"));
        for (JsonObject tool : llm.requests.get(0).tools) {
            assertNotEquals("关闭后工具表不得注册 FinishTask", "FinishTask",
                    tool.getAsJsonObject("function").get("name").getAsString());
        }
        for (EventList.Ev e : h.controller.eventList().snapshot()) {
            assertNotEquals("关闭后不应产生 NUDGE 事件", EventList.Kind.NUDGE, e.kind);
        }
    }

    /** 2026-12-24：主会话请求带 session-id=会话 UUID；多轮一致；换模型 UUID 不变 */
    @Test
    public void sessionIdHeader_mainUsesSessionUuidAndSurvivesModelSwitch() throws Exception {
        Path jar = tmp.newFolder("jar-sid-main").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        String uuid = h.session.sessionUuid;
        assertNotNull("新会话必须有 sessionUuid", uuid);
        assertEquals(36, uuid.length());

        FakeLlmClient first = m.created.get(0);
        addFinishTurn(first, "你好");
        m.send(h, "第一轮");
        awaitRequests(h, first, 1);
        assertEquals("主会话请求带 session-id=会话 UUID", uuid, first.requests.get(0).sessionId);

        addFinishTurn(first, "第二轮回复");
        m.send(h, "第二轮");
        awaitRequests(h, first, 2);
        assertEquals("同一会话多轮请求 session-id 不变", uuid, first.requests.get(1).sessionId);

        m.applyModelChanged();
        FakeLlmClient next = m.created.get(1);
        addFinishTurn(next, "换模型后的回复");
        m.send(h, "第三轮");
        awaitRequests(h, next, 1);
        assertEquals("换模型后仍用同一会话 UUID", uuid, next.requests.get(0).sessionId);
        assertEquals(uuid, h.session.sessionUuid);
    }

    /** 2026-12-24：旧会话没有 sessionUuid → 请求不带 session-id（不补生成、不迁移） */
    @Test
    public void sessionIdHeader_oldSessionWithoutUuid_sendsNoHeader() throws Exception {
        Path jar = tmp.newFolder("jar-sid-old").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w-old").getPath(), "deepseek-v4-flash");
        s.title = "旧会话";
        s.sessionUuid = null; // 模拟旧会话 JSON：没有新字段
        s.messages.add(Message.user("旧消息"));
        new SessionStore(dir).save(s);

        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models, true);
        final CountDownLatch restored = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("恢复出错: " + message); }
            @Override public void onSessionsRestored() { restored.countDown(); }
        });
        m.restoreAllSessionsAsync();
        assertTrue("后台恢复未完成", restored.await(10, TimeUnit.SECONDS));

        SessionHandle h = m.sessions().get(0);
        assertNull("旧会话没有 UUID 就保持 null", h.session.sessionUuid);
        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "回复");
        m.send(h, "新消息");
        awaitRequests(h, llm, 1);
        assertNull("旧会话请求不得发送 session-id 头", llm.requests.get(0).sessionId);
    }

    /** 2026-12-24：恢复会话后 sessionUuid 不变；子代理编号从持久化的 subAgentSeq 续编（不复用），
     *  续编后的子代理请求带 <uuid>-sub-<N>，且新序号在派发前已落盘 */
    @Test
    public void sessionIdHeader_restoredSessionSubAgentContinuesNumbering() throws Exception {
        Path jar = tmp.newFolder("jar-sid-restore").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w-restore").getPath(), "deepseek-v4-flash");
        s.title = "恢复会话";
        s.sessionUuid = "fixed-uuid-restore";
        s.subAgentSeq = 2;
        s.messages.add(Message.user("历史消息"));
        new SessionStore(dir).save(s);

        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models, true);
        final CountDownLatch restored = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("恢复出错: " + message); }
            @Override public void onSessionsRestored() { restored.countDown(); }
        });
        m.restoreAllSessionsAsync();
        assertTrue("后台恢复未完成", restored.await(10, TimeUnit.SECONDS));

        SessionHandle h = m.sessions().get(0);
        assertEquals("fixed-uuid-restore", h.session.sessionUuid);
        assertEquals(2, h.session.subAgentSeq);
        FakeLlmClient llm = m.created.get(0);
        addFinishTurn(llm, "子代理3完成");
        JsonObject args = new JsonObject();
        args.addProperty("description", "任务三");
        h.loop.runSubAgent(args);

        assertEquals(1, llm.requests.size());
        assertEquals("重启续编：下一个子代理是 -sub-3", "fixed-uuid-restore-sub-3",
                llm.requests.get(0).sessionId);
        assertEquals(3, h.session.subAgentSeq);
        Session persisted = new SessionStore(dir).load(s.id);
        assertEquals("派发前新序号已落盘（重启不再复用 3）", 3, persisted.subAgentSeq);
        assertEquals("fixed-uuid-restore", persisted.sessionUuid);
    }

    /** 间谍子类：拦截 newLlm 注入 FakeLlmClient（真实 DeepSeekClient 构造不连网但无法断言关闭） */
    private static class SpyManager extends SessionManager {
        final List<FakeLlmClient> created = new ArrayList<FakeLlmClient>();

        SpyManager(ConfirmUi ui, Config config, Path jar, WorkspaceManager ws,
                   ModelManager models) {
            super(ui, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }

        /** 延迟恢复构造：created 列表在 super 之后才初始化，恢复路径要等构造完成再走
         *  （否则 super 内回调 newLlm 时 created 仍为 null） */
        SpyManager(ConfirmUi ui, Config config, Path jar, WorkspaceManager ws,
                   ModelManager models, boolean deferRestore) {
            super(ui, config, jar, ws, models, new ArrayList<Skill>(), null, null, deferRestore);
        }

        @Override
        public LlmClient newLlm(ModelConfig mc) {
            FakeLlmClient f = new FakeLlmClient();
            created.add(f);
            return f;
        }
    }

    /** 带可插拔工具管理器的会话管理器（tools.json 落在临时 jar 目录） */
    private SessionManager newManager(com.minion.core.tools.plugin.ToolPluginManager plugins) throws Exception {
        Path jar = tmp.newFolder("jar-plugins").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        return new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), plugins, null);
    }

    /** 插件工具无条件注册进会话 registry，可见性由 gate 按启用状态决定 */
    @Test
    public void pluginToolsGatedInSessionRegistry() throws Exception {
        Path jar = tmp.newFolder("jar-tools").toPath();
        com.minion.core.tools.plugin.ToolPluginManager plugins =
                new com.minion.core.tools.plugin.ToolPluginManager(
                        com.minion.core.tools.plugin.ToolStore.load(jar));
        SessionManager m = newManager(plugins);
        SessionHandle h = m.createSession(null);
        com.minion.core.tools.ToolRegistry reg = h.loop.registry();

        // 默认全不启用：插件工具一个都不可见，内置工具照常
        assertNull(reg.get("DbMysql"));
        assertNull(reg.get("DbPostgres"));
        assertNull(reg.get("DbOracle"));
        assertNotNull("内置工具不受 gate 影响", reg.get("Read"));
        assertNotNull(reg.get("Bash"));

        // 启用后同一个 registry 立即可见（拉模式：无需重建会话）
        plugins.setEnabled("oracle", true);
        assertNotNull(reg.get("DbOracle"));
        assertNull("未启用的 mysql 仍不可见", reg.get("DbMysql"));

        // schemas 同步反映（这就是「描述词是否注入」的判定处）
        int withOracle = reg.schemas().size();
        plugins.setEnabled("mysql", true);
        assertEquals(withOracle + 1, reg.schemas().size());
        assertNotNull(reg.get("DbMysql"));
        plugins.setEnabled("mysql", false);
        assertEquals(withOracle, reg.schemas().size());
        assertNull(reg.get("DbMysql"));
        assertNotNull(reg.get("DbOracle"));
        assertSame("SessionManager 应暴露同一个 plugins 实例", plugins, m.plugins());
    }

    /** 未装配插件管理器（测试/异常路径）：会话照常创建，只有内置工具 */
    @Test
    public void nullPluginManagerStillCreatesSession() throws Exception {
        SessionManager m = newManager((com.minion.core.tools.plugin.ToolPluginManager) null);
        SessionHandle h = m.createSession(null);
        assertNotNull(h.loop.registry().get("Read"));
        assertNull(h.loop.registry().get("DbMysql"));
        assertNull(m.plugins());
    }

    /** 删除会话：会话临时目录（子代理报告/工具超限落盘）一并递归删除（落盘信息生命周期=会话） */
    @Test
    public void deleteSession_removesSessionTmpDir() throws Exception {
        Path jar = tmp.newFolder("jar-tmp-del").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = wsWithDefault(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path tmpDir = jar.resolve(".session").resolve("tmp").resolve(h.id);
        Files.createDirectories(tmpDir);
        Files.write(tmpDir.resolve("subagent-report-1-1-1.txt"),
                "报告".getBytes(StandardCharsets.UTF_8));

        m.deleteSession(h);

        assertFalse("删除会话必须连带删除落盘信息", Files.exists(tmpDir));
    }

    /** 构造一个「无任何工作空间」的 manager（workspace.json 缺失，组件不补默认空间） */
    private SessionManager newManagerWithoutWorkspace() throws Exception {
        Path jar = tmp.newFolder("jarEmpty").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        return new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
    }

    /** 无工作空间：各入口均为空态且不抛 NPE（CHM.get(null) 是主要雷点） */
    @Test
    public void noWorkspace_isSafeAndEmpty() throws Exception {
        SessionManager m = newManagerWithoutWorkspace();
        assertEquals(0, m.sessions().size());
        assertNull(m.createSession(null));
        assertTrue(m.currentSkills().isEmpty());
        assertNull(m.currentWorkspaceDir());
        m.switchWorkspace(null);   // 空参数不抛
        m.switchWorkspace("nope"); // 不存在不抛
        assertNull(m.currentSession());
    }

    /** 无工作空间时新建首个空间：自动成为当前 + 通知 UI + 可建会话 */
    @Test
    public void addFirstWorkspace_becomesCurrentAndNotifies() throws Exception {
        final int[] changed = {0};
        SessionManager m = newManagerWithoutWorkspace();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { changed[0]++; }
            @Override public void onError(String message) { fail(message); }
        });
        Path proj = tmp.newFolder("projFirst").toPath();
        assertTrue(m.addWorkspace("p1", proj.toString(), null, null));
        assertEquals(1, changed[0]);                       // UI 据此退出空状态
        assertEquals("p1", m.workspaces().currentName());
        assertEquals(proj.toString(), m.currentWorkspaceDir());
        assertNotNull(m.createSession(null));
    }

    /** 删除最后一个工作空间：允许，回到无空间空态 */
    @Test
    public void deleteLastWorkspace_allowsEmpty() throws Exception {
        SessionManager m = newManager(); // 仅 default
        assertNotNull(m.createSession(null));
        assertTrue(m.deleteWorkspace("default"));
        assertEquals(0, m.workspaces().list().size());
        assertEquals(0, m.sessions().size());
        assertNull(m.createSession(null));
    }
}
