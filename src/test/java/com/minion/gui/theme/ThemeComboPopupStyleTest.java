package com.minion.gui.theme;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 回归：ComboBox 弹层的 ListView 必须有独立的不透明底色（2026-12-17）。
 * 全局 .list-view { -fx-background-color: transparent; } 会把弹层一起变透明，
 * 导致弹层选项和下层栏位文字重叠；这里用更具体的 .combo-box-popup > .list-view 覆盖。
 */
public class ThemeComboPopupStyleTest {

    @Test
    public void comboBoxPopupList_hasOpaqueBackground() throws Exception {
        String css = readTheme();
        String selector = ".combo-box-popup > .list-view";
        int at = css.indexOf(selector);
        assertTrue("theme.css 缺少下拉弹层不透明底色规则", at >= 0);
        int brace = css.indexOf('{', at);
        int end = css.indexOf('}', brace);
        assertTrue(brace > at && end > brace);
        String block = css.substring(brace + 1, end);
        assertTrue("弹层 ListView 必须显式设置背景色: " + block,
                block.matches("(?s).*-fx-background-color\\s*:\\s*#[0-9A-Fa-f]{6}\\s*;.*"));
        assertFalse("弹层 ListView 背景不得为 transparent: " + block,
                block.contains("-fx-background-color: transparent"));
        // 全局列表透明底仍保留（侧栏/弹窗内列表依赖它融于面板）
        int generic = css.indexOf(".list-view {");
        assertTrue(generic >= 0);
        String genericBlock = css.substring(generic, css.indexOf('}', generic));
        assertTrue("全局 .list-view 透明底不应被误删: " + genericBlock,
                genericBlock.contains("-fx-background-color: transparent"));
    }

    @Test
    public void comboBoxPopupCells_areReadableOnOpaqueBackground() throws Exception {
        String css = readTheme();
        String selector = ".combo-box-popup > .list-view .list-cell";
        int at = css.indexOf(selector);
        assertTrue("theme.css 缺少下拉弹层单元样式", at >= 0);
        int brace = css.indexOf('{', at);
        int end = css.indexOf('}', brace);
        String block = css.substring(brace + 1, end);
        assertTrue("弹层单元文字必须有明确可读颜色: " + block, block.contains("-fx-text-fill: #"));
    }

    private static String readTheme() throws Exception {
        InputStream in = ThemeComboPopupStyleTest.class.getResourceAsStream(Theme.STYLESHEET);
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
