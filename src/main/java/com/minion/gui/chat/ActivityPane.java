package com.minion.gui.chat;

import com.minion.gui.StatusDot;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * C-10 子代理活动右侧停靠面板（JavaFX 8）：与 docs/previews/c10-activity-preview.html 对齐——
 * 顶栏（呼吸点/统计/筛选）、带状态的卡片列表、展开区（运行中按时间分色显示最近日志，
 * 完成显示完整最终报告，失败显示错误框），底部为提示与彩色图例。卡片默认全部收起，点击展开/收起。
 */
public final class ActivityPane extends VBox {

    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    /** 最近日志区域最大高度（与预览图 .log max-height:198px 同口径） */
    private static final double LOG_MAX_HEIGHT = 198;

    private final SessionManager manager;
    private final Set<Integer> expanded = new HashSet<Integer>();
    private Button toggleButton;
    private String filter = "all";
    private ScrollPane listScroll;
    private final VBox listBox = new VBox(8);

    public ActivityPane(SessionManager manager) {
        this.manager = manager;
        getStyleClass().add("activity-pane");
        setPrefWidth(388);
        setMinWidth(360);
        setMaxWidth(388);
        listBox.getStyleClass().add("activity-list");
        setVisible(false);
        setManaged(false);
    }

    public void setToggleButton(Button b) {
        this.toggleButton = b;
        syncAvailability();
    }

    public void show() {
        SessionHandle current = manager.currentSession();
        if (current == null || current.controller.activities().isEmpty()) return;
        refresh();
        setVisible(true);
        setManaged(true);
        syncToggle();
    }

    public void hide() {
        if (!isVisible()) return;
        StatusDot.stopPulseIn(this); // 隐藏前停呼吸点动画，防动画强引用节点
        setVisible(false);
        setManaged(false);
        expanded.clear();
        syncToggle();
    }

    public void toggle() {
        if (isVisible()) hide(); else show();
    }

    /** 只有当前会话实际使用过子代理（内存中登记过 Activity）时才显示“子代理活动”入口。 */
    public void syncAvailability() {
        SessionHandle current = manager.currentSession();
        int n = current == null || current.controller == null
                ? 0 : current.controller.activities().size();
        if (toggleButton != null) {
            updateToggle(n);
        }
        if (n == 0 && isVisible()) hide();
    }

    private void updateToggle(int n) {
        if (toggleButton == null) return;
        boolean show = n > 0;
        toggleButton.setVisible(show);
        toggleButton.setManaged(show);
        toggleButton.setText("子代理活动 " + n);
        toggleButton.setAccessibleText((isVisible() ? "隐藏" : "显示") + "子代理活动，共 " + n + " 个");
    }

    private void syncToggle() {
        if (toggleButton == null) return;
        if (!toggleButton.getStyleClass().contains("activity-toggle")) {
            toggleButton.getStyleClass().add("activity-toggle");
        }
        toggleButton.getStyleClass().remove("open");
        if (isVisible()) toggleButton.getStyleClass().add("open");
        toggleButton.setAccessibleText(isVisible() ? "隐藏子代理活动" : "显示子代理活动");
    }

    /** 重建面板内容；由 1 秒 FX Timeline 或用户交互调用。 */
    public void refresh() {
        double oldScroll = listScroll == null ? 0 : listScroll.getVvalue();
        StatusDot.stopPulseIn(this); // 旧头部的呼吸点即将被丢弃：先停动画
        getChildren().clear();
        SessionHandle h = manager.currentSession();
        List<SessionController.Activity> all = h == null
                ? new ArrayList<SessionController.Activity>() : h.controller.activities();
        int running = 0, done = 0, failed = 0;
        for (SessionController.Activity a : all) {
            if (a.failed) failed++;
            else if (a.done) done++;
            else running++;
        }
        updateToggle(all.size());

        // header：呼吸绿点 + 标题 / 统计 / 筛选（计数独立着色）
        Circle pulse = new Circle(4);
        pulse.getStyleClass().add("activity-pulse");
        StatusDot.startPulse(pulse);
        Label title = new Label("子代理活动");
        title.getStyleClass().add("activity-title");
        HBox titleBox = new HBox(8, pulse, title);
        titleBox.setAlignment(Pos.CENTER_LEFT);
        Button close = new Button("×");
        close.getStyleClass().add("activity-close");
        close.setAccessibleText("关闭子代理活动面板");
        close.setOnAction(e -> hide());
        Region hs = new Region();
        HBox.setHgrow(hs, Priority.ALWAYS);
        HBox titleRow = new HBox(8, titleBox, hs, close);
        titleRow.setAlignment(Pos.CENTER_LEFT);
        Label sub = new Label(running + " 个运行中 · " + done + " 个完成 · " + failed + " 个失败");
        sub.getStyleClass().add("activity-sub");
        HBox filters = new HBox(5);
        filters.getStyleClass().add("activity-filters");
        filters.getChildren().addAll(
                filterButton("全部", all.size(), "all"),
                filterButton("运行中", running, "running"),
                filterButton("完成", done, "done"),
                filterButton("失败", failed, "failed"));
        VBox header = new VBox(7, titleRow, sub, filters);
        header.getStyleClass().add("activity-head");
        getChildren().add(header);

        // list：按编号升序（与 HTML 预览 1→n 一致）
        listBox.getChildren().clear();
        int visible = 0;
        for (int i = 0; i < all.size(); i++) {
            SessionController.Activity a = all.get(i);
            String state = a.failed ? "failed" : (a.done ? "done" : "running");
            if (!"all".equals(filter) && !filter.equals(state)) continue;
            visible++;
            listBox.getChildren().add(card(a, state));
        }
        if (visible == 0) {
            Label none = new Label(all.isEmpty() ? "暂无子代理活动" : "当前筛选下没有子代理活动");
            none.getStyleClass().add("activity-empty");
            listBox.getChildren().add(none);
        }
        listScroll = new ScrollPane(listBox);
        listScroll.setFitToWidth(true);
        listScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        listScroll.getStyleClass().add("activity-scroll");
        VBox.setVgrow(listScroll, Priority.ALWAYS);
        getChildren().add(listScroll);
        final double keep = oldScroll;
        javafx.application.Platform.runLater(() -> {
            if (listScroll != null) listScroll.setVvalue(keep);
        });

        // footer：提示 + 彩色图例
        Label hint = new Label("点击条目展开 / 收起日志");
        hint.getStyleClass().add("activity-foot-hint");
        HBox legend = new HBox(9);
        legend.getStyleClass().add("activity-legend");
        legend.setAlignment(Pos.CENTER_LEFT);
        legend.getChildren().addAll(
                legendItem("运行", "running"),
                legendItem("完成", "done"),
                legendItem("失败", "failed"));
        Region fs = new Region();
        HBox.setHgrow(fs, Priority.ALWAYS);
        HBox foot = new HBox(10, hint, fs, legend);
        foot.setAlignment(Pos.CENTER_LEFT);
        foot.getStyleClass().add("activity-foot");
        getChildren().add(foot);
    }

    private Button filterButton(String text, int count, final String key) {
        Label name = new Label(text);
        name.getStyleClass().add("activity-filter-text");
        Label num = new Label(String.valueOf(count));
        num.getStyleClass().add("activity-filter-count");
        HBox graphic = new HBox(5, name, num);
        graphic.setAlignment(Pos.CENTER);
        graphic.setMouseTransparent(true);
        Button b = new Button();
        b.setGraphic(graphic);
        b.getStyleClass().add("activity-filter");
        if (key.equals(filter)) b.getStyleClass().add("active");
        b.setAccessibleText("筛选" + text + "，共 " + count + " 个");
        b.setOnAction(e -> { filter = key; refresh(); });
        return b;
    }

    private static HBox legendItem(String text, String state) {
        Circle dot = new Circle(2.5);
        dot.getStyleClass().addAll("activity-legend-dot", state);
        Label label = new Label(text);
        label.getStyleClass().add("activity-legend-text");
        HBox item = new HBox(4, dot, label);
        item.setAlignment(Pos.CENTER_LEFT);
        return item;
    }

    VBox card(final SessionController.Activity a, final String state) {
        final boolean open = isOpen(a, state);
        Label no = new Label(String.valueOf(a.no));
        no.getStyleClass().addAll("activity-no", state);
        Label title = new Label(taskSummary(a.description));
        title.getStyleClass().add("activity-item-title");
        title.setWrapText(false);
        title.setMinWidth(0);
        title.setMaxWidth(Double.MAX_VALUE);
        VBox main = new VBox(2);
        main.getChildren().add(title);
        String subtitle = taskSubtitle(a.description);
        if (!subtitle.isEmpty()) {
            Label desc = new Label(subtitle);
            desc.getStyleClass().add("activity-item-desc");
            desc.setWrapText(false);
            desc.setMinWidth(0);
            desc.setMaxWidth(Double.MAX_VALUE);
            main.getChildren().add(desc);
        }
        HBox.setHgrow(main, Priority.ALWAYS);
        main.setMinWidth(0);

        Label pill = new Label(a.failed ? "失败" : (a.done ? "完成" : "运行中"));
        Circle pillDot = new Circle(2.5);
        pillDot.getStyleClass().add("activity-pill-dot");
        pill.setGraphic(pillDot);
        pill.setGraphicTextGap(5);
        pill.getStyleClass().addAll("activity-pill", state);
        Label elapsed = new Label(formatElapsed(a));
        elapsed.getStyleClass().add("activity-elapsed");
        Label chev = new Label("›");
        chev.getStyleClass().add("activity-chevron");
        if (open) {
            chev.getStyleClass().add("open");
            chev.setRotate(90);
        }
        HBox side = new HBox(6, pill, elapsed, chev);
        side.setAlignment(Pos.CENTER_RIGHT);
        HBox summary = new HBox(8, no, main, side);
        summary.setAlignment(Pos.TOP_LEFT);
        summary.setPadding(new Insets(10, 10, 9, 11));
        // 摘要行铺满卡片内容宽（Button.graphic 默认按 pref 显示）：减去列表左右内边距 24 与卡片描边 2
        summary.prefWidthProperty().bind(listBox.widthProperty().subtract(26));
        Button head = new Button();
        head.setGraphic(summary);
        head.setMaxWidth(Double.MAX_VALUE);
        head.getStyleClass().add("activity-summary");
        head.setAccessibleText("子代理" + a.no + "，" + taskSummary(a.description) + "，"
                + (a.failed ? "失败" : (a.done ? "完成" : "运行中")) + "，点击"
                + (open ? "收起" : "展开") + "详情");
        Tooltip tip = new Tooltip(taskText(a));
        tip.setWrapText(true);
        tip.setMaxWidth(420);
        head.setTooltip(tip);
        head.setOnAction(e -> {
            toggleOpen(a, state);
            refresh();
        });
        VBox card = new VBox();
        card.getStyleClass().addAll("activity-card", state);
        if (open) card.getStyleClass().add("open");
        card.getChildren().add(head);
        if (open) {
            card.getChildren().add(body(a, state));
        }
        return card;
    }

    /** 展开区：与预览图一致，只放最近日志 / 最终报告 / 失败详情，不再额外显示“初始任务”段。 */
    private VBox body(SessionController.Activity a, String state) {
        VBox body = new VBox(7);
        body.getStyleClass().add("activity-body");
        if ("done".equals(state)) {
            body.getChildren().addAll(bodyHead("最终报告", false), reportText(finalReportText(a, state)));
        } else if ("failed".equals(state)) {
            body.getChildren().addAll(bodyHead("失败详情", false), errorBox(finalReportText(a, state)));
        } else {
            body.getChildren().addAll(bodyHead("最近日志", true), logView(a));
        }
        return body;
    }

    private static HBox bodyHead(String labelText, boolean live) {
        Label left = new Label(labelText);
        left.getStyleClass().add("activity-body-label");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        Label right;
        if (live) {
            right = new Label("实时更新");
            Circle dot = new Circle(2);
            dot.getStyleClass().add("activity-live-dot");
            right.setGraphic(dot);
            right.setGraphicTextGap(5);
            right.getStyleClass().add("activity-live-text");
        } else {
            right = new Label("已结束");
            right.getStyleClass().add("activity-body-status");
        }
        HBox row = new HBox(8, left, spacer, right);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("activity-body-head");
        return row;
    }

    private Node logView(SessionController.Activity a) {
        List<SessionController.Activity.LogEntry> entries = a.entriesSnapshot();
        VBox lines = new VBox(2);
        lines.getStyleClass().add("activity-log");
        if (entries.isEmpty()) {
            Label none = new Label("（暂无日志）");
            none.getStyleClass().add("activity-log-text");
            none.setWrapText(true);
            lines.getChildren().add(none);
        } else {
            for (SessionController.Activity.LogEntry e : entries) {
                Label time = new Label(formatLogTime(e.time));
                time.getStyleClass().add("activity-log-time");
                Label text = new Label(e.text == null ? "" : e.text);
                text.getStyleClass().addAll("activity-log-text", logKindStyle(e.kind));
                text.setWrapText(true);
                text.setMinWidth(0);
                text.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(text, Priority.ALWAYS);
                HBox row = new HBox(8, time, text);
                row.setAlignment(Pos.TOP_LEFT);
                row.getStyleClass().add("activity-log-line");
                lines.getChildren().add(row);
            }
        }
        ScrollPane scroll = new ScrollPane(lines);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.getStyleClass().add("activity-log-scroll");
        scroll.setMinHeight(0);
        // 估算高度并限高 198px：日志超出后内部滚动，不把卡片撑得过长
        double estimated = 16 + entries.size() * 24;
        scroll.setPrefHeight(Math.min(LOG_MAX_HEIGHT, Math.max(36, estimated)));
        scroll.setMaxHeight(LOG_MAX_HEIGHT);
        return scroll;
    }

    private static Label reportText(String text) {
        Label report = new Label(text);
        report.getStyleClass().add("activity-report");
        report.setWrapText(true);
        report.setMinWidth(0);
        report.setMaxWidth(Double.MAX_VALUE);
        return report;
    }

    private static TextFlow errorBox(String text) {
        Text prefix = new Text("执行失败：");
        prefix.getStyleClass().add("activity-error-title");
        Text detail = new Text(text == null ? "" : text);
        detail.getStyleClass().add("activity-error-text");
        TextFlow box = new TextFlow(prefix, detail);
        box.getStyleClass().add("activity-error-box");
        box.setMaxWidth(Double.MAX_VALUE);
        return box;
    }

    private static String formatLogTime(long millis) {
        return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
                .toLocalTime().format(LOG_TIME);
    }

    private static String logKindStyle(SessionController.Activity.LogKind kind) {
        if (kind == null) return "content";
        switch (kind) {
            case THINK: return "think";
            case TOOL: return "tool";
            case OK: return "ok";
            case ERR: return "err";
            case NOTICE: return "notice";
            default: return "content";
        }
    }

    /** 卡片默认全部收起；用户点击后才进入展开集合（切换会话/隐藏面板时清空）。 */
    boolean isOpen(SessionController.Activity a, String state) {
        return expanded.contains(a.no);
    }

    /** 切换展开状态；默认全部收起。 */
    boolean toggleOpen(SessionController.Activity a, String state) {
        if (!expanded.remove(a.no)) expanded.add(a.no);
        return expanded.contains(a.no);
    }

    static boolean isTerminal(String state) {
        return "done".equals(state) || "failed".equals(state);
    }

    private static int cutEnd(String s, int max) {
        if (s.length() <= max) return s.length();
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return end;
    }

    private static String firstLine(String task) {
        if (task == null || task.trim().isEmpty()) return "";
        String text = task.trim();
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        return first.trim().replaceAll("\\s+", " ");
    }

    /** 卡片标题：任务说明首行摘要（48 字截断）；完整说明见卡片 Tooltip。 */
    static String taskSummary(String task) {
        String line = firstLine(task);
        if (line.isEmpty()) return "子代理任务";
        int end = cutEnd(line, 48);
        return end < line.length() ? line.substring(0, end) + "…" : line;
    }

    /** 卡片副标题：标题截断后的剩余文字 + 后续行，压成一行（80 字截断）；无剩余返回空串。 */
    static String taskSubtitle(String task) {
        if (task == null || task.trim().isEmpty()) return "";
        String text = task.trim();
        int nl = text.indexOf('\n');
        String first = (nl < 0 ? text : text.substring(0, nl)).trim().replaceAll("\\s+", " ");
        String rest = nl < 0 ? "" : text.substring(nl + 1).trim().replaceAll("\\s+", " ");
        StringBuilder sb = new StringBuilder();
        int end = cutEnd(first, 48);
        if (end < first.length()) sb.append(first.substring(end));
        if (!rest.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(rest);
        }
        String out = sb.toString().trim();
        if (out.isEmpty()) return "";
        int cut = cutEnd(out, 80);
        return cut < out.length() ? out.substring(0, cut) + "…" : out;
    }

    static String taskText(SessionController.Activity a) {
        return a.description == null || a.description.trim().isEmpty()
                ? "（无任务说明）" : a.description.trim();
    }

    /** 终态只显示报告/失败信息；报告为空也不回退到过程日志（日志不完整且会淹没结论）。 */
    static String finalReportText(SessionController.Activity a, String state) {
        String report = a.report;
        if (report != null && !report.trim().isEmpty()) return report.trim();
        return "failed".equals(state) ? "（无失败详情）" : "（无最终报告）";
    }

    private static String formatElapsed(SessionController.Activity a) {
        long end = a.endedAt > 0 ? a.endedAt : System.currentTimeMillis();
        long sec = Math.max(0, (end - a.startedAt) / 1000);
        if (a.done || a.failed) return sec + "s";
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }
}
