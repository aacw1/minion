package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 运行指示器已用时（2026-12-25，JFXPanel 真实组件）：切会话整体复位后按 SessionHandle 的运行起点续计，
 * 不归零；多个会话的起点互不串台；同一回合反复 sync 不重置；新回合跟随新起点。
 */
public class RunningIndicatorElapsedTest {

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

    /** 读取胶囊右侧已用时文本（仅 FX 线程调用） */
    private static String elapsedText(RunningIndicator ind) {
        for (Node n : ind.getChildrenUnmodifiable()) {
            if (n instanceof Label && n.getStyleClass().contains("running-indicator-time")) {
                return ((Label) n).getText();
            }
        }
        throw new AssertionError("未找到已用时 Label");
    }

    /** 起点距今的已用时文本：允许调用瞬间跨秒（比当前时刻小 0~1 秒都算对） */
    private static void assertElapsedAbout(String message, String actual, long startedAt) {
        long elapsed = System.currentTimeMillis() - startedAt;
        String current = RunningIndicator.formatElapsed(elapsed);
        String previous = RunningIndicator.formatElapsed(elapsed - 1000L);
        assertTrue(message + "：实际=" + actual + "，期望=" + current + "/" + previous,
                actual.equals(current) || actual.equals(previous));
    }

    /** 核心回归：运行 1:05 后切走（整体复位）再切回，按会话起点恢复 1:05，而不是 0:00 */
    @Test
    public void elapsed_continuesAfterSwitchBack() throws Exception {
        onFx(() -> {
            RunningIndicator ind = new RunningIndicator();
            try {
                long start = System.currentTimeMillis() - 65_000L;
                ind.setRunning(true, start);
                assertEquals("1:05", elapsedText(ind));

                ind.setRunning(false); // bindIndicator 切换归属：整体复位
                assertEquals("0:00", elapsedText(ind));

                ind.setRunning(true, start); // 切回：syncIndicator 传入会话保存的起点
                assertEquals("1:05", elapsedText(ind));
                return null;
            } finally {
                ind.setRunning(false);
            }
        });
    }

    /** 两个运行中会话各有起点：切到 B 显示 B 的时长，切回 A 显示 A 的时长，互不串台也不归零 */
    @Test
    public void elapsed_perSessionStart_noCrossTalk() throws Exception {
        onFx(() -> {
            RunningIndicator ind = new RunningIndicator();
            try {
                long now = System.currentTimeMillis();
                long startA = now - 125_000L; // 2:05
                long startB = now - 5_000L;   // 0:05
                ind.setRunning(true, startA);
                assertEquals("2:05", elapsedText(ind));

                ind.setRunning(false);
                ind.setRunning(true, startB);
                assertElapsedAbout("切到 B 应显示 B 自己的已用时", elapsedText(ind), startB);

                ind.setRunning(false);
                ind.setRunning(true, startA);
                assertElapsedAbout("切回 A 应续计 A 的已用时", elapsedText(ind), startA);
                return null;
            } finally {
                ind.setRunning(false);
            }
        });
    }

    /** 同一回合反复 sync（同一起点）不重置计时；未传起点的单参调用在运行中也沿用当前起点 */
    @Test
    public void elapsed_sameRunRepeatedSyncDoesNotReset() throws Exception {
        onFx(() -> {
            RunningIndicator ind = new RunningIndicator();
            try {
                long start = System.currentTimeMillis() - 65_000L;
                ind.setRunning(true, start);
                assertEquals("1:05", elapsedText(ind));

                ind.setRunning(true, start); // 配置/重试/提问等任意事件触发的重复 sync
                ind.setRunning(true, start);
                assertEquals("同一回合重复 sync 不得重置", "1:05", elapsedText(ind));

                ind.setRunning(true); // 兼容单参入口：原本在运行，沿用当前起点
                assertEquals("单参 setRunning(true) 不得重置", "1:05", elapsedText(ind));
                return null;
            } finally {
                ind.setRunning(false);
            }
        });
    }

    /** 合并事件：同一实例未经过 setRunning(false) 直接收到新起点的 running=true，应按新起点重算 */
    @Test
    public void elapsed_changedStart_refreshesForNewRun() throws Exception {
        onFx(() -> {
            RunningIndicator ind = new RunningIndicator();
            try {
                long now = System.currentTimeMillis();
                long oldStart = now - 125_000L;
                long newStart = now - 5_000L;
                ind.setRunning(true, oldStart);
                assertEquals("2:05", elapsedText(ind));

                ind.setRunning(true, newStart); // 旧回合结束+新回合开始的合并刷新
                assertElapsedAbout("新起点应刷新为新回合的已用时", elapsedText(ind), newStart);
                return null;
            } finally {
                ind.setRunning(false);
            }
        });
    }

    /** 结束复位：已用时清 0:00 并隐藏；下一回合（未提供起点）从 0:00 起算 */
    @Test
    public void elapsed_resetOnStop_thenNewRunFromZero() throws Exception {
        onFx(() -> {
            RunningIndicator ind = new RunningIndicator();
            try {
                ind.setRunning(true, System.currentTimeMillis() - 65_000L);
                assertEquals("1:05", elapsedText(ind));
                assertTrue(ind.isVisible());

                ind.setRunning(false);
                assertEquals("结束复位", "0:00", elapsedText(ind));
                assertTrue("结束应隐藏", !ind.isVisible());

                ind.setRunning(true);
                assertEquals("新回合从 0:00 起算", "0:00", elapsedText(ind));
                return null;
            } finally {
                ind.setRunning(false);
            }
        });
    }
}
