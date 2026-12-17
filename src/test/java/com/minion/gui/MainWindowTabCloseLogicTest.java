package com.minion.gui;

import com.minion.gui.theme.Theme;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 页签右键关闭（2026-12-17）的纯逻辑与样式：菜单文案、关闭其他/所有的目标选择、
 * 批量关闭确认文案（含运行中会话时只确认一次）与深色菜单样式。
 */
public class MainWindowTabCloseLogicTest {

    @Test
    public void menuTexts_matchRequirement() {
        assertEquals("关闭其他", MainWindow.TAB_MENU_CLOSE_OTHERS);
        assertEquals("关闭所有", MainWindow.TAB_MENU_CLOSE_ALL);
    }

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

    @Test
    public void contextMenuCss_isDarkOpaqueAndReadable() throws Exception {
        String css = readTheme();
        String menuBlock = ruleBlock(css, ".context-menu {");
        assertTrue("右键菜单需要深色不透明背景: " + menuBlock,
                menuBlock.contains("-fx-background-color: #111821"));
        assertFalse("右键菜单背景不得透明（会与正文文字重叠）: " + menuBlock,
                menuBlock.contains("-fx-background-color: transparent"));
        assertTrue("右键菜单需要描边", menuBlock.contains("-fx-border-color: #2A3543"));
        assertTrue("右键菜单需要有圆角与阴影", menuBlock.contains("-fx-background-radius: 8")
                && menuBlock.contains("-fx-effect: dropshadow"));

        String itemBlock = ruleBlock(css, ".context-menu .menu-item {");
        assertTrue("菜单项需要有内边距: " + itemBlock, itemBlock.contains("-fx-padding: 6 12 6 12"));
        String labelBlock = ruleBlock(css, ".context-menu .menu-item > .label {");
        assertTrue("菜单项文字应为可读浅色: " + labelBlock, labelBlock.contains("-fx-text-fill: #D4DEEA"));
        String focusedBlock = ruleBlock(css, ".context-menu .menu-item:focused {");
        assertTrue("悬停/聚焦项需要高亮底: " + focusedBlock,
                focusedBlock.contains("-fx-background-color: #1B2738"));
        String focusedLabel = ruleBlock(css, ".context-menu .menu-item:focused > .label {");
        assertTrue(focusedLabel.contains("-fx-text-fill: #F3F7FC"));
        String disabledLabel = ruleBlock(css, ".context-menu .menu-item:disabled > .label {");
        assertTrue("禁用的「关闭其他」应显示为弱文字: " + disabledLabel,
                disabledLabel.contains("-fx-text-fill: #5A6A80"));
    }

    private static String ruleBlock(String css, String selector) {
        int at = css.indexOf(selector);
        assertTrue("theme.css 缺少规则: " + selector, at >= 0);
        int brace = css.indexOf('{', at);
        int end = css.indexOf('}', brace);
        assertTrue("规则块不完整: " + selector, brace > at && end > brace);
        return css.substring(brace + 1, end);
    }

    private static String readTheme() throws Exception {
        InputStream in = MainWindowTabCloseLogicTest.class.getResourceAsStream(Theme.STYLESHEET);
        assertTrue("找不到主题样式资源 " + Theme.STYLESHEET, in != null);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }
}
