package com.minion.gui.plugin;

import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 工具页顶部提示（2026-12-17）：提示位于所有工具行之上，文案/样式固定为已确认口径；
 * 只做提示展示，不影响工具行的数量与开关/刷新逻辑。
 */
public class ToolsPaneHintTest {

    private static JFXPanel fxHost; // 强引用：防 JFXPanel 被回收导致 toolkit 退出

    @BeforeClass
    public static void initFx() throws Exception {
        if (fxHost == null) {
            final CountDownLatch latch = new CountDownLatch(1);
            javax.swing.SwingUtilities.invokeAndWait(new Runnable() {
                @Override public void run() {
                    fxHost = new JFXPanel(); // 构造即启动 JavaFX toolkit
                    latch.countDown();
                }
            });
            assertTrue("JavaFX toolkit 启动超时", latch.await(20, TimeUnit.SECONDS));
            Platform.setImplicitExit(false);
        }
    }

    private static <T> T onFx(Callable<T> body) throws Exception {
        final Object[] result = new Object[1];
        final Throwable[] error = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(new Runnable() {
            @Override public void run() {
                try {
                    result[0] = body.call();
                } catch (Throwable t) {
                    error[0] = t;
                } finally {
                    done.countDown();
                }
            }
        });
        assertTrue("FX 任务超时", done.await(20, TimeUnit.SECONDS));
        if (error[0] != null) throw new AssertionError(error[0]);
        @SuppressWarnings("unchecked") T out = (T) result[0];
        return out;
    }

    @Test
    public void topHint_isFirstChildAboveAllToolRows() throws Exception {
        onFx(() -> {
            Path dir = Files.createTempDirectory("tools-hint-test");
            ToolStore store = ToolStore.load(dir);
            ToolPluginManager plugins = new ToolPluginManager(store);
            Node node = ToolsPane.build(plugins, null);
            assertTrue("工具页根节点应为 VBox", node instanceof VBox);
            VBox root = (VBox) node;

            assertEquals("提示 + 每个工具一行", 1 + plugins.plugins().size(), root.getChildren().size());
            Node first = root.getChildren().get(0);
            assertTrue("第一个子节点必须是提示 Label", first instanceof Label);
            Label hint = (Label) first;
            assertEquals(ToolsPane.TOP_HINT_TEXT, hint.getText());
            assertTrue("提示需要自动换行", hint.isWrapText());
            assertTrue("提示铺满内容区宽度", hint.getMaxWidth() == Double.MAX_VALUE);
            assertTrue("提示带 tools-hint 样式类", hint.getStyleClass().contains("tools-hint"));

            // 已确认的口径：明确点名 Excel、Word，并说明与任务成功率的关系
            String text = ToolsPane.TOP_HINT_TEXT;
            assertTrue(text.contains("尽量只开启当前任务需要的工具"));
            assertTrue(text.contains("Excel"));
            assertTrue(text.contains("Word"));
            assertTrue(text.contains("无关的工具"));
            assertTrue(text.contains("任务成功率"));

            // 提示之下仍是完整工具行（每行一个启用 CheckBox），没有挤掉/合并任何行
            for (int i = 1; i < root.getChildren().size(); i++) {
                Node row = root.getChildren().get(i);
                assertTrue("第 " + i + " 个子节点应为工具行 HBox", row instanceof javafx.scene.layout.HBox);
                assertTrue("工具行应保留启用开关",
                        !((javafx.scene.layout.HBox) row).lookupAll(".check-box").isEmpty());
            }
            return null;
        });
    }

    @Test
    public void topHint_hasWarmBannerStyleAfterDialogLabelRule() throws Exception {
        String css = readTheme();
        int at = css.indexOf(".dialog-pane .tools-hint");
        assertTrue("theme.css 缺少工具页提示样式", at >= 0);
        int brace = css.indexOf('{', at);
        int end = css.indexOf('}', brace);
        assertTrue(brace > at && end > brace);
        String block = css.substring(brace + 1, end);
        assertTrue("提示条应有暖色底: " + block, block.contains("-fx-background-color: #201B10"));
        assertTrue("提示条应有暖色描边: " + block, block.contains("-fx-border-color: #4A3A1A"));
        assertTrue("提示文字应为可读暖色: " + block, block.contains("-fx-text-fill: #F4D79B"));
        assertNotNull(block);
        int labelRule = css.indexOf(".dialog-pane .label { -fx-text-fill: #E9EEF6; }");
        assertTrue("提示规则必须排在 .dialog-pane .label 之后，才能覆盖默认白字", labelRule >= 0 && labelRule < at);
    }

    private static String readTheme() throws Exception {
        InputStream in = ToolsPaneHintTest.class.getResourceAsStream(Theme.STYLESHEET);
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
