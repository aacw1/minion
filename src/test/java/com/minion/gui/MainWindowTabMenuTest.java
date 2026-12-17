package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 页签右键菜单（2026-12-17）：两个选项的顺序/文案、点击回调接线，
 * 以及「关闭其他」按每次弹出时的页签数刷新禁用态（只有 1 个页签时置灰）。
 */
public class MainWindowTabMenuTest {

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
    public void menu_hasTwoItemsInOrder_andInvokesCallbacks() throws Exception {
        onFx(() -> {
            final int[] calls = new int[2];
            final int[] open = {3};
            ContextMenu menu = MainWindow.buildTabContextMenu(
                    () -> calls[0]++, () -> calls[1]++, () -> open[0]);
            List<MenuItem> items = menu.getItems();
            assertEquals("菜单只有两个选项", 2, items.size());
            assertEquals(MainWindow.TAB_MENU_CLOSE_OTHERS, items.get(0).getText());
            assertEquals(MainWindow.TAB_MENU_CLOSE_ALL, items.get(1).getText());
            assertFalse("多页签时关闭其他可用", items.get(0).isDisable());
            assertFalse("关闭所有始终可用", items.get(1).isDisable());

            items.get(0).fire();
            assertEquals("点击关闭其他只触发对应回调", 1, calls[0]);
            assertEquals(0, calls[1]);
            items.get(1).fire();
            assertEquals(1, calls[0]);
            assertEquals("点击关闭所有只触发对应回调", 1, calls[1]);
            return null;
        });
    }

    @Test
    public void closeOthersDisabled_refreshesOnMenuShowing() throws Exception {
        onFx(() -> {
            final int[] open = {1};
            ContextMenu menu = MainWindow.buildTabContextMenu(() -> { }, () -> { }, () -> open[0]);
            MenuItem closeOthers = menu.getItems().get(0);
            MenuItem closeAll = menu.getItems().get(1);
            assertTrue("初始仅 1 个页签时关闭其他置灰", closeOthers.isDisable());
            assertFalse("关闭所有始终可用", closeAll.isDisable());

            Stage stage = new Stage(); // 仅用于构造 WindowEvent，不显示
            try {
                open[0] = 2;
                menu.getOnShowing().handle(new WindowEvent(stage, WindowEvent.WINDOW_SHOWING));
                assertFalse("打开第二个页签后再弹出应可用", closeOthers.isDisable());
                open[0] = 1;
                menu.getOnShowing().handle(new WindowEvent(stage, WindowEvent.WINDOW_SHOWING));
                assertTrue("页签减到 1 个后再弹出应重新置灰", closeOthers.isDisable());
                assertFalse("刷新禁用态不影响关闭所有", closeAll.isDisable());
            } finally {
                stage.close();
            }
            return null;
        });
    }
}
