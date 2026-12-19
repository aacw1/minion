package com.minion.gui;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 页签右键关闭（2026-12-17）的纯逻辑：关闭其他/所有的目标选择、
 * 批量关闭确认文案（含运行中会话时只确认一次）。
 */
public class MainWindowTabCloseLogicTest {

    @Test
    public void closeOthersEnabled_onlyWhenAtLeastTwoTabs() {
        assertFalse(MainWindow.canCloseOtherTabs(0));
        assertFalse("只有 1 个页签时没有其他可关，置灰", MainWindow.canCloseOtherTabs(1));
        assertTrue(MainWindow.canCloseOtherTabs(2));
        assertTrue(MainWindow.canCloseOtherTabs(5));
    }

    @Test
    public void tabsForCloseOthers_keepsRightClickedTabAndPreservesOrder() {
        List<String> open = new ArrayList<String>(Arrays.asList("a", "b", "c", "d"));
        // 实战中 keep 是 Tab 对象（按引用比对）；这里用同一列表里的元素引用
        assertEquals(Arrays.asList("b", "c", "d"),
                MainWindow.tabsForCloseOthers(open, open.get(0)));
        assertEquals(Arrays.asList("a", "b", "d"),
                MainWindow.tabsForCloseOthers(open, open.get(2)));
        assertEquals(Arrays.asList("a", "b", "c"),
                MainWindow.tabsForCloseOthers(open, open.get(3)));
        assertEquals("原页签列表不得被改动", Arrays.asList("a", "b", "c", "d"), open);
    }

    @Test
    public void tabsForCloseOthers_singleTabOrMissingKeep_isEmpty() {
        List<String> one = Collections.singletonList("only");
        assertTrue("只有一个页签时没有其他可关",
                MainWindow.tabsForCloseOthers(one, one.get(0)).isEmpty());
        List<String> open = Arrays.asList("a", "b", "c");
        assertTrue("右键页签已不在页签列表时不得误关全部",
                MainWindow.tabsForCloseOthers(open, "gone").isEmpty());
    }

    @Test
    public void tabsForCloseOthers_nullInputs_safe() {
        assertTrue(MainWindow.tabsForCloseOthers(null, "x").isEmpty());
        List<String> open = Arrays.asList("a", "b");
        assertTrue(MainWindow.tabsForCloseOthers(open, null).isEmpty());
    }

    @Test
    public void confirmMessage_noRunningSession_skipsDialog() {
        assertNull(MainWindow.closeTabsConfirmMessage(null));
        assertNull(MainWindow.closeTabsConfirmMessage(Collections.<String>emptyList()));
    }

    @Test
    public void confirmMessage_singleRunning_reusesExistingWording() {
        assertEquals("会话「修复登录」正在运行，关闭将中断运行，确认关闭？",
                MainWindow.closeTabsConfirmMessage(Collections.singletonList("修复登录")));
        assertEquals("会话「(新会话)」正在运行，关闭将中断运行，确认关闭？",
                MainWindow.closeTabsConfirmMessage(Collections.<String>singletonList(null)));
    }

    @Test
    public void confirmMessage_multipleRunning_reportsCountOnce() {
        assertEquals("有 2 个会话正在运行，关闭将中断运行，确认关闭？",
                MainWindow.closeTabsConfirmMessage(Arrays.asList("A", "B")));
        assertEquals("有 3 个会话正在运行，关闭将中断运行，确认关闭？",
                MainWindow.closeTabsConfirmMessage(Arrays.asList("A", null, "C")));
    }

}
