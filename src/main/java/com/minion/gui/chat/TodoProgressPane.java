package com.minion.gui.chat;

import com.minion.core.agent.TodoList;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;

import java.util.List;

/**
 * 正文下方的任务进度栏（DSH 风格）：使用过 TodoWrite 且当前有未收起任务时显示一行进度摘要；
 * 点击展开查看完整任务清单，展开高度由自身占用，上方正文区域随之收窄、不覆盖正文。
 */
public final class TodoProgressPane extends VBox {

    private final SessionManager manager;
    private boolean expanded;
    private String currentSessionId;
    private String lastSignature = "";
    private final VBox card = new VBox();

    public TodoProgressPane(SessionManager manager) {
        this.manager = manager;
        getStyleClass().add("todo-pane");
        setPadding(new Insets(8, 0, 0, 0)); // 与上方正文留白；下方 InputView 自带 10px 上间距
        card.getStyleClass().add("todo-card");
        card.setMinWidth(0);
        card.setPrefWidth(740);
        card.setMaxWidth(740);
        card.setFillWidth(true);
        HBox row = new HBox(card);
        row.setAlignment(Pos.CENTER);
        row.setPadding(new Insets(0, 24, 0, 24)); // 与 InputView 的 740px 内容列 + 24px 呼吸边一致
        HBox.setHgrow(card, Priority.ALWAYS);
        getChildren().add(row);
        setVisible(false);
        setManaged(false);
    }

    /** 由 1 秒 FX Timeline 调用；数据/展开态未变时直接跳过，避免重建列表丢滚动位置。 */
    public void refresh() {
        SessionHandle h = manager.currentSession();
        if (h == null || h.session == null || h.session.todos == null) {
            reset(null);
            return;
        }
        List<TodoList.TodoItem> items = h.session.todos.snapshot();
        if (!shouldShow(items, h.session.todos.isDismissed())) {
            reset(h.id);
            return;
        }
        if (currentSessionId == null || !currentSessionId.equals(h.id)) {
            currentSessionId = h.id;
            expanded = false;
        }
        StringBuilder sig = new StringBuilder(h.id).append('|').append(expanded);
        for (TodoList.TodoItem it : items) {
            sig.append('|').append(it.done ? '1' : '0').append(':').append(it.text);
        }
        String signature = sig.toString();
        if (signature.equals(lastSignature) && isVisible()) return;
        lastSignature = signature;
        card.getChildren().clear();
        card.getStyleClass().remove("expanded");

        int done = 0;
        String current = null;
        for (TodoList.TodoItem it : items) {
            if (it.done) done++;
            else if (current == null) current = it.text;
        }
        final int total = items.size();
        final int doneCount = done;

        Label title = new Label("任务进度");
        title.getStyleClass().add("todo-title");
        ProgressBar bar = new ProgressBar(total == 0 ? 0 : doneCount / (double) total);
        bar.getStyleClass().add("todo-progress-bar");
        bar.setPrefWidth(112);
        bar.setMinWidth(112);
        bar.setMaxWidth(112);
        Label count = new Label(doneCount + "/" + total);
        count.getStyleClass().add("todo-count");
        Label currentLabel = new Label(current == null ? "全部完成" : current);
        currentLabel.getStyleClass().add("todo-current");
        currentLabel.setMinWidth(0);
        currentLabel.setMaxWidth(Double.MAX_VALUE);
        currentLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        HBox.setHgrow(currentLabel, Priority.ALWAYS);
        Label toggle = new Label(expanded ? "收起 ▴" : "展开 ▾");
        toggle.getStyleClass().add("todo-toggle");
        HBox summary = new HBox(8, title, bar, count, currentLabel, toggle);
        summary.setAlignment(Pos.CENTER_LEFT);
        summary.getStyleClass().add("todo-summary");
        summary.setCursor(Cursor.HAND);
        summary.setFocusTraversable(true);
        summary.setAccessibleText("任务进度 " + doneCount + " / " + total + "，"
                + (expanded ? "点击收起任务" : "点击展开全部任务"));
        summary.setOnMouseClicked(e -> toggleExpanded());
        summary.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER || e.getCode() == KeyCode.SPACE) {
                e.consume();
                toggleExpanded();
            }
        });
        card.getChildren().add(summary);

        if (expanded) {
            VBox list = new VBox(4);
            list.getStyleClass().add("todo-list");
            int currentIndex = -1;
            for (int i = 0; i < items.size(); i++) {
                if (!items.get(i).done) { currentIndex = i; break; }
            }
            for (int i = 0; i < items.size(); i++) {
                TodoList.TodoItem it = items.get(i);
                SVGPath icon = it.done ? IconFactory.check() : IconFactory.dot();
                IconFactory.size(icon, it.done ? 12 : 9);
                icon.getStyleClass().add(it.done ? "todo-icon-done" : "todo-icon-pending");
                Label text = new Label(it.text == null ? "" : it.text);
                text.getStyleClass().add("todo-text");
                text.setWrapText(true);
                text.setMinWidth(0);
                text.setMaxWidth(Double.MAX_VALUE);
                HBox.setHgrow(text, Priority.ALWAYS);
                HBox row = new HBox(8, icon, text);
                row.setAlignment(Pos.CENTER_LEFT);
                row.getStyleClass().add("todo-item");
                if (it.done) row.getStyleClass().add("done");
                if (i == currentIndex) row.getStyleClass().add("current");
                list.getChildren().add(row);
            }
            ScrollPane scroll = new ScrollPane(list);
            scroll.setFitToWidth(true);
            scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            scroll.getStyleClass().add("todo-list-scroll");
            double wanted = Math.min(188, 18 + items.size() * 28);
            scroll.setPrefHeight(wanted);
            scroll.setMaxHeight(188);
            card.getChildren().add(scroll);
            card.getStyleClass().add("expanded");
        }
        setVisible(true);
        setManaged(true);
    }

    /** 进度栏显示条件：任务清单非空且未被用户后续消息收起。纯函数，便于单测。 */
    static boolean shouldShow(List<TodoList.TodoItem> items, boolean dismissed) {
        return !dismissed && items != null && !items.isEmpty();
    }

    private void toggleExpanded() {
        expanded = !expanded;
        refresh();
    }

    private void reset(String sid) {
        currentSessionId = sid;
        expanded = false;
        lastSignature = "";
        card.getChildren().clear();
        card.getStyleClass().remove("expanded");
        setVisible(false);
        setManaged(false);
    }
}
