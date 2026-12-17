package com.minion.gui.input;

import com.minion.core.agent.StatsLine;
import javafx.animation.AnimationTimer;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.ArcType;
import javafx.scene.shape.StrokeLineCap;

/**
 * 上下文环形进度圈（v3：36px 环 + 居中百分比外显）。
 * Canvas 自绘背景环+进度弧；悬停仍显示完整 tooltip（大小/占比/剩余自动压缩；>30% 提示点击立即压缩）；
 * 压缩中显示旋转弧且不可点击。点击语义、阈值与纯静态逻辑保持原接口不变。
 *
 * 组件本体需 FX toolkit 不单测，纯静态逻辑（arcAngle/compressable/formatInfo/percentText）由单测覆盖。
 */
public class ContextRing extends StackPane {

    /** 可点击压缩阈值：超过 30% 才可点击（代码常量，不加配置项） */
    public static final double COMPRESS_HINT_PCT = 0.3;

    private static final double SIZE = 36;      // v3：环与点击区放大到 36px，中央可容纳两位百分比
    private static final double STROKE = 3;
    private static final Color RING_BG = Color.web("#22303F");
    private static final Color RING_NORMAL = Color.web("#5A6779");
    private static final Color RING_HOT = Color.web("#FF8A65");

    private final Canvas canvas = new Canvas(SIZE, SIZE);
    private final Label percentLabel = new Label("0%");
    private int used;
    private int max;
    private boolean running;
    private boolean compressing;
    private double threshold = 0.8;
    private Runnable onCompress;

    private final Label infoLine = new Label();
    private final Label hintLine = new Label();
    /** 压缩中旋转动画：每秒一圈、固定弧长 300°；动画循环内每帧重绘，结束自动停。 */
    private final AnimationTimer spinner = new AnimationTimer() {
        @Override public void handle(long now) {
            if (!compressing) { stop(); return; }
            repaint(now / 1_000_000); // 纳秒 → 毫秒
        }
    };

    public ContextRing() {
        getStyleClass().add("ctx-ring");
        setMinSize(SIZE, SIZE);
        setPrefSize(SIZE, SIZE);
        setMaxSize(SIZE, SIZE);
        percentLabel.getStyleClass().add("ctx-ring-label");
        percentLabel.setMouseTransparent(true);
        canvas.setMouseTransparent(true);
        getChildren().addAll(canvas, percentLabel);

        hintLine.setStyle("-fx-text-fill: #8B98AC;");
        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(3);
        box.getChildren().addAll(infoLine, hintLine);
        Tooltip tip = new Tooltip();
        tip.setGraphic(box);
        tip.setStyle("-fx-show-delay: 300ms;");
        Tooltip.install(this, tip);

        hoverProperty().addListener((obs, ov, nv) -> repaint(-1));
        setOnMouseClicked(e -> {
            if (compressable(compressing, running, pct()) && onCompress != null) onCompress.run();
        });
        updateLabelAppearance();
        repaint(-1);
    }

    /** 上下文统计更新（InputView 转发；threshold 为自动压缩阈值 0~1） */
    public void update(int used, int max, double threshold, boolean running) {
        this.used = used;
        this.max = max;
        this.threshold = threshold;
        this.running = running;
        refreshTooltip();
        updateLabelAppearance();
        repaint(-1);
    }

    /** 运行态变化（Tooltip 第二行文案/可点击判定依据） */
    public void setRunning(boolean running) {
        this.running = running;
        refreshTooltip();
        updateLabelAppearance();
        repaint(-1);
    }

    /** 压缩中状态：true 启动旋转动画，false 停止并重绘静态进度。 */
    public void setCompressing(boolean compressing) {
        this.compressing = compressing;
        refreshTooltip();
        updateLabelAppearance();
        if (compressing) {
            spinner.start();
        } else {
            spinner.stop();
            repaint(-1);
        }
    }

    /** 点击压缩动作注入（InputView：current!=null 时提交会话线程执行 compactNow） */
    public void setOnCompress(Runnable onCompress) { this.onCompress = onCompress; }

    private double pct() { return max > 0 ? (double) used / max : 0; }

    /** 中央外显的百分比文案（纯函数供单测）：0~100 取整并钳制。 */
    static String percentText(int used, int max) {
        int pct = max > 0 ? (int) Math.round(used * 100.0 / max) : 0;
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        return pct + "%";
    }

    private void updateLabelAppearance() {
        percentLabel.setText(percentText(used, max));
        percentLabel.getStyleClass().remove("hot");
        if (compressing || pct() > COMPRESS_HINT_PCT) percentLabel.getStyleClass().add("hot");
    }

    private void refreshTooltip() {
        infoLine.setText(formatInfo(used, max, threshold));
        boolean over = pct() > COMPRESS_HINT_PCT;
        if (compressing) {
            hintLine.setText("正在压缩中");
        } else {
            hintLine.setText(over ? (running ? "运行中不可压缩" : "点击立即压缩") : "");
        }
        hintLine.setVisible(over || compressing);
        hintLine.setManaged(over || compressing);
    }

    private void repaint(long nowMs) {
        GraphicsContext gc = canvas.getGraphicsContext2D();
        double w = SIZE, h = SIZE;
        gc.clearRect(0, 0, w, h);
        double cx = w / 2;
        double cy = h / 2;
        double r = Math.min(w, h) / 2 - STROKE / 2 - 0.5;
        gc.setLineWidth(STROKE);
        gc.setStroke(RING_BG);
        gc.strokeOval(cx - r, cy - r, 2 * r, 2 * r);
        gc.setLineCap(StrokeLineCap.ROUND);
        if (compressing) {
            double start = nowMs < 0 ? 0 : (nowMs % 1000) / 1000.0 * 360;
            gc.setStroke(RING_HOT);
            gc.strokeArc(cx - r, cy - r, 2 * r, 2 * r, start, 300, ArcType.OPEN);
            return;
        }
        double p = pct();
        Color c = p > COMPRESS_HINT_PCT ? RING_HOT : RING_NORMAL;
        if (isHover()) c = c.brighter();
        gc.setStroke(c);
        gc.strokeArc(cx - r, cy - r, 2 * r, 2 * r, -90, arcAngle(p), ArcType.OPEN);
    }

    /** 百分比 → 进度弧角度（0~360，越界钳制；静态可单测） */
    static double arcAngle(double pct) {
        double p = pct < 0 ? 0 : (pct > 1 ? 1 : pct);
        return p * 360;
    }

    /** 可点击压缩判定：非压缩中、非运行中且占比 > 30%（严格超过；静态可单测） */
    static boolean compressable(boolean compressing, boolean running, double pct) {
        return !compressing && !running && pct > COMPRESS_HINT_PCT;
    }

    /** 悬停第一行文案：上下文大小98k,占比70%,剩余10%自动压缩（k 格式复用 StatsLine.formatTokens；
     *  剩余 = 阈值百分比 − 当前占比，负值钳 0；静态可单测） */
    static String formatInfo(int used, int max, double threshold) {
        int pct = max > 0 ? (int) Math.round(used * 100.0 / max) : 0;
        int remain = max > 0 ? (int) Math.round(threshold * 100.0 - pct) : 0;
        if (remain < 0) remain = 0;
        return "上下文大小" + StatsLine.formatTokens(used) + ",占比" + pct + "%,剩余" + remain + "%自动压缩";
    }
}
