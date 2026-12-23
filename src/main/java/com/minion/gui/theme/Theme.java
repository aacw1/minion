package com.minion.gui.theme;

import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Dialog;
import javafx.scene.control.DialogPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Window;

import java.util.Locale;

/** 主题工具：样式表路径常量 + 弹窗深色挂载（Dialog 不继承 Scene 样式表，须显式添加） */
public final class Theme {

    public static final String STYLESHEET = "/theme/theme.css";

    private Theme() { }

    /** 给弹窗挂深色样式表（Alert/TextInputDialog/Dialog 均为 Dialog 子类，getDialogPane() 可用）；
     *  同时写入当前环境解析出的字体族（JavaFX 8 的 CSS 字体列表不会逐项回退，见 UiFonts） */
    public static void style(Dialog<?> d) {
        if (d != null && d.getDialogPane() != null) {
            d.getDialogPane().getStylesheets().add(STYLESHEET);
            UiFonts.apply(d.getDialogPane());
            // JavaFX 8 Linux 的输入法按键路径有窗口生命周期竞态（JDK-8301219，JavaFX 22 才修），
            // 只在 Linux 装延迟关闭的规避；Windows 行为不变
            if (isLinux()) installDialogKeyGuard(d.getDialogPane());
        }
    }

    /** Linux：规避 JavaFX 8 GTK 输入法按键路径的 use-after-free。
     *
     *  <p>JavaFX 8 在 Linux 上，文本框获得焦点并启用 XIM 后，按键先走 {@code filterIME()} →
     *  {@code process_key()}，而保护 WindowContext 不被释放的 {@code EventsCounterHelper} 在 IME 处理
     *  <b>之后</b>才创建。若这次按键的 Java 处理里关闭了对话框（Dialog 默认按钮的 Enter、取消按钮/关窗的
     *  Esc 都是按键处理中同步关闭），后续同一次按键还要派发的 KEY_TYPED 就会访问已释放的原生窗口 →
     *  {@code libglass.so} / {@code libglassgtk3.so} 内 SIGSEGV/SIGABRT（偶发）。上游修复
     *  （JDK-8301219 / JDK-8087368）只进了 JavaFX 22，JDK 8 没有。</p>
     *
     *  <p>规避手段：DialogPane 的 capture 过滤器把 Enter/Esc 的 KEY_PRESSED 先 consume，下一轮 FX
     *  事件循环再用 {@link Platform#runLater} 原样重放同一按键。默认按钮/取消按钮的 accelerator、
     *  TextArea 回车换行等 JavaFX 语义都不变，只是「关闭窗口」移出了原生按键回调，等 WindowContext
     *  真正释放时同一次原生按键早就派发完毕。</p>
     *
     * <p>包级可见：单测可直接调用（不依赖当前 OS），生产入口仍由 {@link #style(Dialog)} 的
     *  {@link #isLinux()} 闸门控制。</p>
     */
    static void installDialogKeyGuard(final DialogPane pane) {
        if (pane == null) return;
        // 同一 pane 重复 style() 不重复装（过滤器自己判断 consumed，重复装也无害，但没必要）
        if (Boolean.TRUE.equals(pane.getProperties().get(DialogKeyGuard.class.getName()))) return;
        pane.getProperties().put(DialogKeyGuard.class.getName(), Boolean.TRUE);
        pane.addEventFilter(KeyEvent.KEY_PRESSED, new DialogKeyGuard(pane));
    }

    /** 只在 Linux 安装规避（含统信/麒麟等 Linux 发行版）；其它平台走 JavaFX 原始行为。 */
    static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    /** 对话框 Enter/Esc 的延迟重放器（每个 DialogPane 一个）。 */
    private static final class DialogKeyGuard implements EventHandler<KeyEvent> {
        private final DialogPane pane;

        DialogKeyGuard(DialogPane pane) {
            this.pane = pane;
        }

        @Override public void handle(KeyEvent e) {
            if (e.getCode() != KeyCode.ENTER && e.getCode() != KeyCode.ESCAPE) return;
            if (e.isConsumed()) return;
            final Scene scene = pane.getScene();
            if (scene == null) return;                // 未挂场景：还没有可被销毁的窗口
            // 复制一份留到下一轮：原事件派发完会被复用/改写；copyFor(…, null) 会清掉 consumed/target。
            final KeyEvent template = (KeyEvent) e.copyFor(e.getSource(), null);
            e.consume();
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    replay(scene, template);
                }
            });
        }

        /** 重放一次：先摘掉本过滤器，同步派发完成后装回。
         *
         *  <p>不能按 KeyEvent 对象身份「打标」跳过自己：{@link Event#fireEvent} 的派发链会不断
         *  {@code copyFor} 出新事件（实测 filter 收到的是副本），标记会丢。</p>
         *
         *  <p>这里已经位于 {@code Platform.runLater} 的 FX 事件循环里，不在原生按键回调栈上，
         *  所以即使本次派发又同步关闭了窗口，也不会踩 JDK-8301219 的「按键回调里释放 WindowContext」。
         *  摘过滤器只影响这一次同步派发：期间新开出的模态对话框用的是各自 pane 上的新 guard。</p>
         */
        private void replay(Scene scene, KeyEvent template) {
            if (pane.getScene() != scene) return;          // 对话框已关闭/换场景：不再重放
            Window window = scene.getWindow();
            if (window == null || !window.isShowing()) return;   // 已关闭（如连按的第二次 Enter）
            Node target = scene.getFocusOwner();
            if (target == null || target.getScene() != scene) target = pane;
            pane.removeEventFilter(KeyEvent.KEY_PRESSED, this);
            try {
                Event.fireEvent(target, template);
            } finally {
                pane.addEventFilter(KeyEvent.KEY_PRESSED, this);
            }
        }
    }
}
