package com.minion.gui;

import com.minion.core.agent.Session;
import com.minion.gui.session.SessionHandle;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 快速切会话时：旧会话迟到的 onSessionActivated runLater 不得再 selectTab/绑定视图。 */
public class MainWindowActivationGuardTest {

    private SessionHandle dummy(String id) {
        return new SessionHandle(id, "ws", Session.create(".", "m"), null, null, id, false, null);
    }

    @Test
    public void staleActivationTask_isAbortedAfterAnotherSessionActivated() {
        SessionHandle a = dummy("session-a");
        SessionHandle b = dummy("session-b");
        try {
            // 任务为 a 排队，但执行前当前会话已经是 b：a 的旧任务必须丢弃，否则 selectTab(a) 会触发监听器
            // 把 currentSession 切回 a，与 b 的已排队任务互相激活形成永不停止的交替循环。
            assertTrue(MainWindow.requiresAbortStaleActivation(b, a));
            assertFalse("当前会话自己的任务应当继续执行", MainWindow.requiresAbortStaleActivation(b, b));
            assertFalse(MainWindow.requiresAbortStaleActivation(a, a));
        } finally {
            a.pool.shutdownNow();
            b.pool.shutdownNow();
        }
    }
}
