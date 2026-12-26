package com.minion.gui;

import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.RotateTransition;
import javafx.animation.Timeline;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Arc;
import javafx.scene.shape.ArcType;
import javafx.scene.shape.Circle;
import javafx.scene.shape.StrokeLineCap;
import javafx.util.Duration;

/**
 * 会话状态图形（对齐 DSH 的状态语言）：
 * 运行中=转圈 spinner（提问挂起时黄点优先），完成=绿色圆点，失败=红点，空闲透明占位。
 * JavaFX 8 无 CSS keyframe；spinner 用 RotateTransition、黄点用呼吸 Timeline，节点丢弃前必须 stopPulseIn 停止，
 * 否则动画会强引用节点造成泄漏（ListView cell / Tab 重建高频路径）。
 */
public final class StatusDot {

    private static final Object ANIM_KEY = new Object();
    private static final Object DOT_KEY = new Object();
    private static final Object SPIN_KEY = new Object();
    private static final double LOW = 0.35;
    private static final double HIGH = 1.0;
    private static final double PERIOD_MS = 1200;
    private static final String STYLE_RUNNING = "status-dot-running";
    private static final String STYLE_ASKING = "status-dot-asking";
    private static final String STYLE_FAILED = "status-dot-failed";
    private static final String STYLE_COMPLETED = "status-dot-completed";

    private StatusDot() { }

    public static Node create(boolean running, boolean askPending) {
        return create(running, askPending, false, false);
    }

    /** 状态槽统一 16×16：运行中显示旋转弧，其余状态显示圆点；空闲无颜色。 */
    public static Node create(boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        Circle dot = new Circle(4);
        dot.getStyleClass().add("status-dot");
        Arc spin = new Arc(6, 6, 5.2, 5.2, 45, 270);
        spin.setType(ArcType.OPEN);
        spin.setFill(Color.TRANSPARENT);
        spin.setStroke(Color.web("#A7B7CB"));
        spin.setStrokeWidth(1.7);
        spin.setStrokeLineCap(StrokeLineCap.ROUND);
        spin.getStyleClass().add("status-spinner");
        spin.setVisible(false);
        spin.setManaged(false);
        StackPane root = new StackPane(dot, spin);
        root.getStyleClass().add("status-slot");
        root.setMinSize(16, 16);
        root.setPrefSize(16, 16);
        root.setMaxSize(16, 16);
        root.setMouseTransparent(true);
        root.getProperties().put(DOT_KEY, dot);
        root.getProperties().put(SPIN_KEY, spin);
        update(root, running, askPending, failed, unreadDone);
        return root;
    }

    public static void update(Node status, boolean running, boolean askPending) {
        update(status, running, askPending, false, false);
    }

    /**
     * 更新已有状态图形（幂等）。askPending 优先于运行中（黄点不是 spinner）；running 且未提问显示 spinner。
     * 完成/失败/空闲时停掉旋转与呼吸，圆点复位可见。
     */
    public static void update(Node status, boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        if (status == null) return;
        Object dotObj = status.getProperties().get(DOT_KEY);
        Object spinObj = status.getProperties().get(SPIN_KEY);
        if (!(dotObj instanceof Circle) || !(spinObj instanceof Arc)) return;
        Circle dot = (Circle) dotObj;
        Arc spin = (Arc) spinObj;
        dot.getStyleClass().removeAll(STYLE_RUNNING, STYLE_ASKING, STYLE_FAILED, STYLE_COMPLETED, "status-dot-unread");
        boolean spinning = isSpinning(running, askPending);
        String style = stateStyleClass(running, askPending, failed, unreadDone);
        if (style != null) dot.getStyleClass().add(style);
        dot.setVisible(!spinning);
        spin.setVisible(spinning);
        spin.setManaged(spinning);
        if (spinning) {
            startSpin(spin);
            stopPulse(dot);
        } else {
            stopPulse(status);
            stopPulse(spin);
            spin.setRotate(0);
        }
        if (animated(running, askPending)) startPulse(dot); else { stopPulse(dot); dot.setOpacity(HIGH); }
    }

    /** 状态 → 圆点样式类（纯函数，供单测）：提问黄优先；运行中交给 spinner，返回 null；完成绿/失败红。 */
    static String stateStyleClass(boolean running, boolean askPending) {
        return stateStyleClass(running, askPending, false, false);
    }

    static String stateStyleClass(boolean running, boolean askPending, boolean failed, boolean unreadDone) {
        if (askPending) return STYLE_ASKING;
        if (running) return null; // spinner
        if (failed) return STYLE_FAILED;
        if (unreadDone) return STYLE_COMPLETED;
        return null;
    }

    /** 运行中且未等待提问 → 显示转圈而不是圆点（纯函数，供单测）。 */
    static boolean isSpinning(boolean running, boolean askPending) {
        return running && !askPending;
    }

    /** 哪些状态使用呼吸圆点：仅黄色提问；运行中由 spinner 接管。 */
    static boolean animated(boolean running, boolean askPending) {
        return askPending;
    }

    private static void startSpin(Arc spin) {
        if (spin.getProperties().containsKey(ANIM_KEY)) return;
        RotateTransition t = new RotateTransition(Duration.millis(850), spin);
        t.setFromAngle(0);
        t.setToAngle(360);
        t.setCycleCount(Animation.INDEFINITE);
        t.setInterpolator(Interpolator.LINEAR);
        spin.getProperties().put(ANIM_KEY, t);
        t.play();
    }

    /** 启动呼吸动画（幂等：已有动画不重复起） */
    public static void startPulse(Circle dot) {
        if (dot == null || dot.getProperties().containsKey(ANIM_KEY)) return;
        Timeline t = new Timeline(
                new KeyFrame(Duration.ZERO, new KeyValue(dot.opacityProperty(), LOW)),
                new KeyFrame(Duration.millis(PERIOD_MS / 2), new KeyValue(dot.opacityProperty(), HIGH)),
                new KeyFrame(Duration.millis(PERIOD_MS), new KeyValue(dot.opacityProperty(), LOW)));
        t.setCycleCount(Animation.INDEFINITE);
        dot.getProperties().put(ANIM_KEY, t);
        t.play();
    }

    /** 停止并移除动画（Timeline/RotateTransition 都存于 ANIM_KEY；节点离开场景图前必须调用） */
    public static void stopPulse(Node node) {
        if (node == null) return;
        Object t = node.getProperties().remove(ANIM_KEY);
        if (t instanceof Animation) ((Animation) t).stop();
    }

    /** 递归停止节点子树内全部状态点动画（ListView 旧 graphic / tab 旧头回收用） */
    public static void stopPulseIn(Node root) {
        if (root == null) return;
        stopPulse(root);
        if (root instanceof StackPane) {
            for (Node c : new java.util.ArrayList<Node>(((StackPane) root).getChildren())) stopPulseIn(c);
        } else if (root instanceof Parent) {
            for (Node c : ((Parent) root).getChildrenUnmodifiable()) stopPulseIn(c);
        }
    }
}
