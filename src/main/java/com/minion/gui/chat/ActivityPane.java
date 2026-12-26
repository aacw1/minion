package com.minion.gui.chat;

import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * C-10 子代理活动右侧停靠面板（JavaFX 8）：与 HTML 预览一致，
 * 按运行/完成/失败筛选，点击条目原位展开日志，运行中耗时实时刷新。
 */
public final class ActivityPane extends VBox {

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

        // header
        Label title = new Label("●  子代理活动");
        title.getStyleClass().add("activity-title");
        Button close = new Button("×");
        close.getStyleClass().add("activity-close");
        close.setAccessibleText("关闭子代理活动面板");
        close.setOnAction(e -> hide());
        Region hs = new Region();
        HBox.setHgrow(hs, Priority.ALWAYS);
        HBox titleRow = new HBox(8, title, hs, close);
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

        // list
        listBox.getStyleClass().add("activity-list");
        listBox.getChildren().clear();
        int visible = 0;
        for (int i = all.size() - 1; i >= 0; i--) {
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

        // footer
        Label hint = new Label("点击条目展开 / 收起日志");
        hint.getStyleClass().add("activity-foot-hint");
        Label legend = new Label("● 运行    ● 完成    ● 失败");
        legend.getStyleClass().add("activity-legend");
        Region fs = new Region();
        HBox.setHgrow(fs, Priority.ALWAYS);
        HBox foot = new HBox(8, hint, fs, legend);
        foot.setAlignment(Pos.CENTER_LEFT);
        foot.getStyleClass().add("activity-foot");
        getChildren().add(foot);
    }

    private Button filterButton(String text, int count, final String key) {
        Button b = new Button(text + " " + count);
        b.getStyleClass().add("activity-filter");
        if (key.equals(filter)) b.getStyleClass().add("active");
        b.setAccessibleText("筛选" + text + "，共 " + count + " 个");
        b.setOnAction(e -> { filter = key; refresh(); });
        return b;
    }

    private VBox card(final SessionController.Activity a, final String state) {
        final boolean open = expanded.contains(a.no);
        Label no = new Label(String.valueOf(a.no));
        no.getStyleClass().addAll("activity-no", state);
        Label title = new Label(a.description == null || a.description.isEmpty() ? "子代理任务" : a.description);
        title.getStyleClass().add("activity-item-title");
        title.setWrapText(false);
        Label desc = new Label(state.equals("failed") ? "执行失败，详情见日志"
                : (a.done ? "任务已完成，点击查看最终报告" : "正在处理，点击查看实时日志"));
        desc.getStyleClass().add("activity-item-desc");
        VBox main = new VBox(2, title, desc);
        HBox.setHgrow(main, Priority.ALWAYS);
        main.setMinWidth(0);
        Label pill = new Label(a.failed ? "● 失败" : (a.done ? "● 完成" : "● 运行中"));
        pill.getStyleClass().addAll("activity-pill", state);
        Label elapsed = new Label(formatElapsed(a));
        elapsed.getStyleClass().add("activity-elapsed");
        Label chev = new Label(open ? "⌄" : "›");
        chev.getStyleClass().add("activity-chevron");
        HBox side = new HBox(5, pill, elapsed, chev);
        side.setAlignment(Pos.TOP_RIGHT);
        HBox summary = new HBox(8, no, main, side);
        summary.setAlignment(Pos.TOP_LEFT);
        summary.setPadding(new Insets(9, 10, 9, 10));
        Button head = new Button();
        head.setGraphic(summary);
        head.setMaxWidth(Double.MAX_VALUE);
        head.getStyleClass().add("activity-summary");
        head.setAccessibleText((a.description == null ? "子代理" : a.description) + "，"
                + (a.failed ? "失败" : (a.done ? "完成" : "运行中")) + "，点击"
                + (open ? "收起" : "展开") + "日志");
        head.setOnAction(e -> {
            if (!expanded.remove(a.no)) expanded.add(a.no);
            refresh();
        });
        VBox card = new VBox();
        card.getStyleClass().addAll("activity-card", state);
        if (open) card.getStyleClass().add("open");
        card.getChildren().add(head);
        if (open) {
            Label detailLabel = new Label(a.failed ? "失败详情" : (a.done ? "最终报告" : "最近日志"));
            detailLabel.getStyleClass().add("activity-body-label");
            String bodyText = a.done && a.report != null && !a.report.trim().isEmpty()
                    ? a.report : a.logText();
            if (bodyText == null || bodyText.trim().isEmpty()) bodyText = "（暂无日志）";
            if (bodyText.length() > 3000) bodyText = bodyText.substring(bodyText.length() - 3000);
            Label detail = new Label(bodyText.trim());
            detail.setWrapText(true);
            detail.setMaxWidth(330);
            detail.getStyleClass().addAll("activity-detail", state);
            VBox body = new VBox(6, detailLabel, detail);
            body.getStyleClass().add("activity-body");
            card.getChildren().add(body);
        }
        return card;
    }

    private static String formatElapsed(SessionController.Activity a) {
        long end = a.endedAt > 0 ? a.endedAt : System.currentTimeMillis();
        long sec = Math.max(0, (end - a.startedAt) / 1000);
        if (a.done || a.failed) return sec + "s";
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }
}
