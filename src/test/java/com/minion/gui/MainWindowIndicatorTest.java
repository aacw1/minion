package com.minion.gui;

import com.minion.gui.session.SessionHandle;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 指示器显示条件：运行中且不在等待用户（提问挂起/确认卡片）；且只接受当前归属会话的事件 */
public class MainWindowIndicatorTest {

    @Test
    public void running_alone_allowed() {
        assertTrue(MainWindow.indicatorAllowed(true, false, false));
    }

    @Test
    public void idle_neverAllowed() {
        assertFalse(MainWindow.indicatorAllowed(false, false, false));
    }

    @Test
    public void askPending_hidesIndicator() {
        assertFalse(MainWindow.indicatorAllowed(true, true, false));
    }

    @Test
    public void confirmSheetShowing_hidesIndicator() {
        assertFalse(MainWindow.indicatorAllowed(true, false, true));
    }

    /** 指示器归属会话隔离：A 的 running/重试事件不能改动已切到 B 的指示器 */
    @Test
    public void indicator_onlyOwnsBoundSession() {
        SessionHandle a = handle("session-a");
        SessionHandle b = handle("session-b");
        try {
            assertTrue(MainWindow.indicatorOwns(a, a));
            assertFalse(MainWindow.indicatorOwns(a, b)); // A 运行中，B 未运行：B 的事件不归 A
            assertFalse(MainWindow.indicatorOwns(b, a));
            assertFalse(MainWindow.indicatorOwns(null, a)); // 无归属：任何事件都忽略
            assertFalse(MainWindow.indicatorOwns(null, null));
        } finally {
            a.pool.shutdownNow();
            b.pool.shutdownNow();
        }
    }

    /** 仅用于归属判定的轻量句柄：构造器只读 id/workspace/title，不启动线程 */
    private static SessionHandle handle(String id) {
        return new SessionHandle(id, "ws", null, null, null, id, false, null);
    }
}
