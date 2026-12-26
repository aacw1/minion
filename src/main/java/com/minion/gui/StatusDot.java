package com.minion.gui;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.shape.Circle;
import javafx.util.Duration;

/**
 * 会话状态点：运行中绿点、等待回答黄点，均带呼吸动画（opacity 0.35↔1.0 往复）。
 * JavaFX 8 不支持 CSS keyframe 动画（-fx-animation 无效），故用 Timeline 实现。
 * 动画 Timeline 以 KeyValue 强引用节点，节点被丢弃前必须 stopPulseIn 回收，
 * 否则每次重建状态点都泄漏一个无限动画（ListView updateItem / tab 重建高频路径）。
 */
public final class StatusDot {

    private static final Object PULSE_KEY = new Object();
    private static final double LOW = 0.35;
    private static final double HIGH = 1.0;
    private static final double PERIOD_MS = 1200;
    private static final String STYLE_RUNNING = "status-dot-running";
    private static final String STYLE_ASKING = "status-dot-asking";
    private static final String STYLE_FAILED = "status-dot-failed";
    private static final String STYLE_UNREAD = "status-dot-unread";

    private StatusDot() {
    }

    /** 建状态点：运行中绿点、提问挂起黄点；空闲点透明但仍占 8px 布局位 */
    public static Circle create(boolean running, boolean askPending) {
        return create(running, askPending, false, false);
    }

    public static Circle create(boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        Circle dot = new Circle(4);
        dot.getStyleClass().add("status-dot");
        update(dot, running, askPending, failed, unreadDone);
        return dot;
    }

    /**
     * 更新已有状态点的颜色与动画（幂等）：askPending 优先于 running。
     * 页签节点会被反复复用，必须按最新状态增删样式类；空闲时停掉 Timeline 并复位透明度，
     * 防上次呼吸停在低透明度、后续激活时出现无动画的暗点。
     */
    public static void update(Circle dot, boolean running, boolean askPending) {
        update(dot, running, askPending, false, false);
    }

    public static void update(Circle dot, boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        if (dot == null) return;
        dot.getStyleClass().removeAll(STYLE_RUNNING, STYLE_ASKING, STYLE_FAILED, STYLE_UNREAD);
        String style = stateStyleClass(running, askPending, failed, unreadDone);
        if (style != null) dot.getStyleClass().add(style);
        if (animated(running, askPending)) {
            startPulse(dot);
        } else {
            stopPulse(dot);
            dot.setOpacity(HIGH);
        }
    }

    /** 状态 → 圆点样式类（纯函数，供单测）：等待回答优先于运行中，空闲无样式类 */
    static String stateStyleClass(boolean running, boolean askPending) {
        return stateStyleClass(running, askPending, false, false);
    }

    static String stateStyleClass(boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        if (askPending) return STYLE_ASKING;
        if (running) return STYLE_RUNNING;
        if (failed) return STYLE_FAILED;
        if (unreadDone) return STYLE_UNREAD;
        return null;
    }

    /** 该状态是否需要呼吸动画（纯函数，供单测） */
    static boolean animated(boolean running, boolean askPending) {
        return running || askPending;
    }

    /** 启动呼吸动画（幂等：已有动画不重复起） */
    public static void startPulse(Circle dot) {
        if (dot.getProperties().containsKey(PULSE_KEY)) return;
        Timeline t = new Timeline(
                new KeyFrame(Duration.ZERO, new KeyValue(dot.opacityProperty(), LOW)),
                new KeyFrame(Duration.millis(PERIOD_MS / 2), new KeyValue(dot.opacityProperty(), HIGH)),
                new KeyFrame(Duration.millis(PERIOD_MS), new KeyValue(dot.opacityProperty(), LOW)));
        t.setCycleCount(Animation.INDEFINITE);
        t.play();
        dot.getProperties().put(PULSE_KEY, t);
    }

    /** 停止并移除动画（动画引用节点，节点离开场景图前必须调用） */
    public static void stopPulse(Node node) {
        Object t = node.getProperties().remove(PULSE_KEY);
        if (t instanceof Timeline) ((Timeline) t).stop();
    }

    /** 递归停止节点子树内全部状态点动画（ListView 旧 graphic / tab 旧头回收用） */
    public static void stopPulseIn(Node root) {
        if (root == null) return;
        stopPulse(root);
        if (root instanceof Parent) {
            for (Node c : ((Parent) root).getChildrenUnmodifiable()) {
                stopPulseIn(c);
            }
        }
    }
}
