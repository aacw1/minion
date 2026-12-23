package com.minion.gui.theme;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.scene.Scene;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.swing.SwingUtilities;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Linux 专用规避（JDK-8301219）：对话框 Enter/Esc 的 KEY_PRESSED 先被 consume，下一轮 FX 事件循环
 * 再原样重放。这里强制安装 guard（绕过 os.name 闸门），在 Windows 上也能回归功能语义。
 */
public class DialogKeyGuardTest {

    private static JFXPanel fxHost; // 强引用：防 JFXPanel 被回收导致 toolkit 退出

    @BeforeClass
    public static void initFx() throws Exception {
        if (fxHost == null) {
            final CountDownLatch latch = new CountDownLatch(1);
            SwingUtilities.invokeAndWait(new Runnable() {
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

    private static KeyEvent key(KeyCode code, boolean shift, boolean ctrl, boolean alt, boolean meta) {
        return new KeyEvent(KeyEvent.KEY_PRESSED, KeyEvent.CHAR_UNDEFINED, KeyEvent.CHAR_UNDEFINED,
                code, shift, ctrl, alt, meta);
    }

    private static KeyEvent key(KeyCode code) {
        return key(code, false, false, false, false);
    }

    /** 真实显示一个以 DialogPane 为根的小窗口（与 Dialog 内部结构一致：ButtonSkin 会把 OK 注册成
     *  Scene accelerator、CANCEL 注册成 cancelButton）。guard 需要在窗口显示前/后装都可以。 */
    private static final class Fixture {
        Stage stage;
        DialogPane pane;
        TextField field;
    }

    private static Fixture shownPane(final boolean guarded) throws Exception {
        return onFx(new Callable<Fixture>() {
            @Override public Fixture call() {
                Fixture f = new Fixture();
                f.pane = new DialogPane();
                f.pane.getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
                f.field = new TextField("abc");
                f.pane.setContent(f.field);
                if (guarded) Theme.installDialogKeyGuard(f.pane);
                f.stage = new Stage();
                f.stage.setScene(new Scene(f.pane, 320, 200));
                f.stage.show();
                return f;
            }
        });
    }

    private static void close(Fixture f) throws Exception {
        onFx(new Callable<Void>() {
            @Override public Void call() {
                if (f.stage != null) f.stage.hide();
                return null;
            }
        });
    }

    /** 压一次 FX 任务：Platform.runLater 是 FIFO，前面排队的延迟重放（如有）已在本任务前执行完。 */
    private static void flushFx() throws Exception {
        onFx(new Callable<Void>() {
            @Override public Void call() { return null; }
        });
    }

    private static AtomicInteger countPresses(final Fixture f, final AtomicReference<KeyEvent> seen) throws Exception {
        final AtomicInteger hits = new AtomicInteger();
        onFx(new Callable<Void>() {
            @Override public Void call() {
                f.pane.addEventHandler(KeyEvent.KEY_PRESSED, new EventHandler<KeyEvent>() {
                    @Override public void handle(KeyEvent e) {
                        if (e.getCode() == KeyCode.ENTER || e.getCode() == KeyCode.ESCAPE) {
                            hits.incrementAndGet();
                            if (seen != null) seen.set(e);
                        }
                    }
                });
                f.field.requestFocus();
                return null;
            }
        });
        return hits;
    }

    @Test
    public void enter_isConsumedNow_andReplayedOnceNextFxTurn() throws Exception {
        Fixture f = shownPane(true);
        try {
            final AtomicReference<KeyEvent> seen = new AtomicReference<KeyEvent>();
            final AtomicInteger hits = countPresses(f, seen);
            final boolean[] immediate = new boolean[1];
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    Event.fireEvent(f.field, key(KeyCode.ENTER));
                    immediate[0] = hits.get() == 0; // 原事件被 guard 吃掉，同轮不应到达处理器
                    return null;
                }
            });
            assertTrue("原 Enter 应被 capture 过滤器 consume", immediate[0]);
            flushFx(); // Platform.runLater FIFO：排在前面的重放任务先执行
            assertEquals("重放后处理器应恰好收到一次", 1, hits.get());
            assertNotNull(seen.get());
            assertEquals(KeyCode.ENTER, seen.get().getCode());
        } finally {
            close(f);
        }
    }

    @Test
    public void escape_isConsumedNow_andReplayedOnceNextFxTurn() throws Exception {
        Fixture f = shownPane(true);
        try {
            final AtomicReference<KeyEvent> seen = new AtomicReference<KeyEvent>();
            final AtomicInteger hits = countPresses(f, seen);
            final boolean[] immediate = new boolean[1];
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    Event.fireEvent(f.field, key(KeyCode.ESCAPE));
                    immediate[0] = hits.get() == 0;
                    return null;
                }
            });
            assertTrue("原 Esc 应被 capture 过滤器 consume", immediate[0]);
            flushFx();
            assertEquals(1, hits.get());
            assertNotNull(seen.get());
            assertEquals(KeyCode.ESCAPE, seen.get().getCode());
        } finally {
            close(f);
        }
    }

    @Test
    public void otherKeys_areNotDelayed() throws Exception {
        Fixture f = shownPane(true);
        try {
            final AtomicInteger aHits = new AtomicInteger();
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    // 挂在 TextField 本身：A 键可能被文本框的 behavior 在冒泡到 DialogPane 前消费
                    f.field.addEventHandler(KeyEvent.KEY_PRESSED, new EventHandler<KeyEvent>() {
                        @Override public void handle(KeyEvent e) {
                            if (e.getCode() == KeyCode.A) aHits.incrementAndGet();
                        }
                    });
                    f.field.requestFocus();
                    Event.fireEvent(f.field, key(KeyCode.A));
                    return null;
                }
            });
            assertEquals("非 Enter/Esc 键不走延迟重放", 1, aHits.get());
            flushFx();
            assertEquals(1, aHits.get());
        } finally {
            close(f);
        }
    }

    @Test
    public void modifiers_surviveReplay() throws Exception {
        Fixture f = shownPane(true);
        try {
            final AtomicReference<KeyEvent> seen = new AtomicReference<KeyEvent>();
            final AtomicInteger hits = countPresses(f, seen);
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    Event.fireEvent(f.field, key(KeyCode.ENTER, true, true, false, false));
                    return null;
                }
            });
            flushFx();
            assertEquals(1, hits.get());
            assertNotNull(seen.get());
            assertTrue("shift 修饰符应保留", seen.get().isShiftDown());
            assertTrue("ctrl 修饰符应保留", seen.get().isControlDown());
        } finally {
            close(f);
        }
    }

    @Test
    public void windowClosedBeforeReplay_eventIsDropped() throws Exception {
        Fixture f = shownPane(true);
        try {
            final AtomicInteger hits = countPresses(f, null);
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    Event.fireEvent(f.field, key(KeyCode.ENTER));
                    f.stage.hide(); // 同轮关闭：下一轮不应再把按键重放到已关闭窗口
                    return null;
                }
            });
            flushFx();
            assertEquals("窗口已关闭后应丢弃待重放事件", 0, hits.get());
        } finally {
            close(f);
        }
    }

    @Test
    public void withoutGuard_enterArrivesImmediately() throws Exception {
        Fixture f = shownPane(false);
        try {
            final AtomicInteger hits = new AtomicInteger();
            onFx(new Callable<Void>() {
                @Override public Void call() {
                    f.pane.addEventHandler(KeyEvent.KEY_PRESSED, new EventHandler<KeyEvent>() {
                        @Override public void handle(KeyEvent e) {
                            if (e.getCode() == KeyCode.ENTER) hits.incrementAndGet();
                        }
                    });
                    f.field.requestFocus();
                    Event.fireEvent(f.field, key(KeyCode.ENTER));
                    return null;
                }
            });
            assertEquals("未装 guard 时保持原始行为：同轮直接到达", 1, hits.get());
        } finally {
            close(f);
        }
    }
}
