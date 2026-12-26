package com.minion.gui.sidebar;

import com.minion.core.llm.Message;
import com.minion.gui.StatusDot;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.animation.PauseTransition;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.Node;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 左侧会话列表：标题 + 最后消息摘要 + 状态点（绿=运行中 / 黄=等待回答）+ 悬停操作按钮（重命名/删除）/ 最近消息时间；单击切换 */
public class SessionListView extends ListView<SessionHandle> {

    private final SessionManager manager;
    /** 删除联动回调（MainWindow 用于移除页签）；创建/删除无 Listener 通知，UI 层自行刷新 */
    private final Consumer<SessionHandle> onDeleted;
    /** 选中联动回调（MainWindow 用于把运行指示器立即绑定到被点击会话，不等视图异步加载完成） */
    private final Consumer<SessionHandle> onSelected;
    private String filterQuery = "";
    private boolean showArchived = false;
    /** 删除缓冲：先从列表隐藏，5 秒后真正落盘删除；期间可从底部撤销条恢复。 */
    private final java.util.Map<String, PauseTransition> pendingDeleteTimers =
            new java.util.HashMap<String, PauseTransition>();
    private final java.util.Set<String> pendingDeleteIds = new java.util.HashSet<String>();
    private ContextMenu undoMenu;

    public SessionListView(final SessionManager manager, final Consumer<SessionHandle> onDeleted,
                           final Consumer<SessionHandle> onSelected) {
        this.manager = manager;
        this.onDeleted = onDeleted;
        this.onSelected = onSelected;
        setCellFactory(v -> new SessionCell());
        // 相对时间周期刷新（60 秒）：5m/3h/2d 不停留初始值；Timeline 运行于 FX 线程，随应用退出自然停止
        javafx.animation.Timeline clock = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.minutes(1), e -> refresh()));
        clock.setCycleCount(javafx.animation.Animation.INDEFINITE);
        clock.play();
        setOnMouseClicked(e -> {
            // 悬停按钮（✎/✕）的点击会冒泡到此 handler：跳过切换，避免误激活会话（按钮事件已由按钮自身处理）
            if (isHoverButton(e.getTarget())) return;
            if (e.getClickCount() != 1) return;
            // 取「实际被点的单元格」而非 selectionModel：选中态可能被排队的 refresh() 重置，
            // 以点击目标为准才能保证点 B 就切到 B（指示器归属也同步用同一个句柄）
            SessionHandle h = clickedItem(e.getTarget());
            if (h == null) h = getSelectionModel().getSelectedItem();
            if (h == null) return;
            // 先切指示器归属（同步）：否则 activateSession 的视图加载/重放排队期间，
            // 仍会显示上一个会话的「正在加载中」；事件按会话过滤后，旧会话事件也无法再点亮指示器
            if (onSelected != null) onSelected.accept(h);
            manager.activateSession(h);
        });
        setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER
                    || e.getCode() == javafx.scene.input.KeyCode.SPACE) {
                SessionHandle h = getSelectionModel().getSelectedItem();
                if (h != null) {
                    e.consume();
                    if (onSelected != null) onSelected.accept(h);
                    manager.activateSession(h);
                }
            }
        });
        Platform.runLater(() -> refresh()); // 初始恢复列表（restoreSessions 无 Listener 通知）
    }

    /** 事件目标（或其父链）所属会话项：命中 ListCell 时返回其 item；空白区/非单元格返回 null */
    private SessionHandle clickedItem(Object target) {
        Node n = target instanceof Node ? (Node) target : null;
        while (n != null) {
            if (n instanceof ListCell) {
                Object item = ((ListCell<?>) n).getItem();
                return item instanceof SessionHandle ? (SessionHandle) item : null;
            }
            n = n.getParent();
        }
        return null;
    }

    /** 事件目标（或其父链）是否为悬停操作按钮（btn-cell）：按钮内部命中 LabeledText 等子节点，故沿父链逐层判断 */
    private boolean isHoverButton(Object target) {
        Node n = target instanceof Node ? (Node) target : null;
        while (n != null) {
            if (n.getStyleClass().contains("btn-cell")) return true;
            n = n.getParent();
        }
        return false;
    }

    public void refresh() {
        Platform.runLater(() -> {
            java.util.List<SessionHandle> items = new ArrayList<SessionHandle>();
            String q = filterQuery == null ? "" : filterQuery.trim().toLowerCase();
            for (SessionHandle h : manager.sessions()) {
                if (pendingDeleteIds.contains(h.id)) continue;
                if (h.session.archived && !showArchived) continue;
                if (q.isEmpty() || matches(h, q)) items.add(h);
            }
            java.util.Collections.sort(items, new java.util.Comparator<SessionHandle>() {
                @Override public int compare(SessionHandle a, SessionHandle b) {
                    if (a.session.archived != b.session.archived) return a.session.archived ? 1 : -1;
                    int p = Boolean.compare(b.session.pinned, a.session.pinned);
                    if (p != 0) return p;
                    return Long.compare(b.session.lastActivityAt, a.session.lastActivityAt);
                }
            });
            getItems().setAll(items);
            SessionHandle cur = manager.currentSession();
            if (cur != null && items.contains(cur)) getSelectionModel().select(cur);
        });
    }

    /** 标题/会话id/最近摘要的本地即时过滤，空查询恢复全部。 */
    public void setFilter(String query) {
        this.filterQuery = query == null ? "" : query;
        refresh();
    }

    public void setShowArchived(boolean show) {
        this.showArchived = show;
        refresh();
    }

    private boolean matches(SessionHandle h, String q) {
        if (h.id != null && h.id.toLowerCase().contains(q)) return true;
        if (h.title != null && h.title.toLowerCase().contains(q)) return true;
        String summary = lastSummary(h);
        return summary != null && summary.toLowerCase().contains(q);
    }

    /**
     * 只更新侧栏中当前可见的该会话状态点，不整表 setAll。
     * running/askPending 变化可能发生在后台运行的其他会话上；整表重建会重置滚动位置并重启动画，
     * 这里按 item 匹配当前 cell 原地换色。不可见 cell 无需处理：后续滚入视口时 updateItem
     * 会按 SessionHandle 的最新状态重建。
     */
    public void updateStatus(final SessionHandle h) {
        if (h == null) return;
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> updateStatus(h));
            return;
        }
        for (Node n : lookupAll(".list-cell")) {
            if (n instanceof SessionCell) {
                SessionCell cell = (SessionCell) n;
                if (cell.getItem() == h) cell.refreshStatus();
            }
        }
    }

    private class SessionCell extends ListCell<SessionHandle> {
        /** 本 cell 当前展示的状态点；updateItem 重建，refreshStatus 原地改色/启停呼吸 */
        private Circle statusDot;

        @Override protected void updateItem(SessionHandle h, boolean empty) {
            super.updateItem(h, empty);
            // 旧 graphic 若带呼吸动画先回收（Timeline 强引用节点，不回收会泄漏）
            StatusDot.stopPulseIn(getGraphic());
            statusDot = null;
            if (empty || h == null) {
                setGraphic(null);
                setText(null);
                setContextMenu(null);
                return;
            }
            String label = h.title == null ? "(新会话)" : h.title;
            Circle dot = StatusDot.create(h.running, h.askPending, h.failed, h.unreadDone);
            statusDot = dot;
            Label name = new Label(label);
            name.getStyleClass().add("cell-text"); // 显式上色：graphic 内 Label 不响应 .list-cell 的 -fx-text-fill
            name.setTextOverrun(OverrunStyle.ELLIPSIS);
            name.setMinWidth(0); // 允许收缩至省略号：长标题不再撑出横向滚动条
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);

            // 右区双态：非悬停显示最近消息时间（5m/3h/2d）；悬停切换为操作按钮
            Label timeLabel = new Label();
            timeLabel.getStyleClass().add("cell-time");
            timeLabel.setMinWidth(Region.USE_PREF_SIZE); // v3 修复：标题过长时 HBox 会把时间挤成「…」，时间必须保住完整宽度
            String t = TimeFormatter.format(lastMessageTs(h), System.currentTimeMillis());
            if (t != null) timeLabel.setText(t);
            SVGPath renameIcon = IconFactory.edit();
            IconFactory.size(renameIcon, 13);
            Button renameBtn = new Button();
            renameBtn.setGraphic(renameIcon);
            renameBtn.getStyleClass().add("btn-cell");
            renameBtn.setTooltip(new Tooltip("重命名"));
            renameBtn.setAccessibleText("重命名");
            renameBtn.setOnAction(e -> doRename(h));
            SVGPath delIcon = IconFactory.delete();
            IconFactory.size(delIcon, 13);
            Button delBtn = new Button();
            delBtn.setGraphic(delIcon);
            delBtn.getStyleClass().add("btn-cell");
            delBtn.setTooltip(new Tooltip("删除"));
            delBtn.setAccessibleText("删除");
            Button pinBtn = new Button(h.session.pinned ? "★" : "☆");
            pinBtn.getStyleClass().add("btn-cell");
            pinBtn.setTooltip(new Tooltip(h.session.pinned ? "取消置顶" : "置顶"));
            pinBtn.setAccessibleText(h.session.pinned ? "取消置顶" : "置顶");
            pinBtn.setOnAction(e -> {
                manager.toggleSessionPinned(h);
                refresh();
            });
            delBtn.setOnAction(e -> doDelete(h));
            renameBtn.setVisible(false);
            renameBtn.setManaged(false);
            delBtn.setVisible(false);
            delBtn.setManaged(false);
            pinBtn.setVisible(false);
            pinBtn.setManaged(false);
            setOnMouseEntered(e -> {
                timeLabel.setVisible(false);
                timeLabel.setManaged(false);
                renameBtn.setVisible(true);
                renameBtn.setManaged(true);
                delBtn.setVisible(true);
                delBtn.setManaged(true);
                pinBtn.setVisible(true);
                pinBtn.setManaged(true);
            });
            setOnMouseExited(e -> {
                timeLabel.setVisible(true);
                timeLabel.setManaged(true);
                renameBtn.setVisible(false);
                renameBtn.setManaged(false);
                delBtn.setVisible(false);
                delBtn.setManaged(false);
                pinBtn.setVisible(false);
                pinBtn.setManaged(false);
            });

            HBox box = new HBox(6);
            box.getChildren().addAll(dot, name, spacer, timeLabel, pinBtn, renameBtn, delBtn);

            javafx.scene.control.ContextMenu menu = new javafx.scene.control.ContextMenu();
            javafx.scene.control.MenuItem pinItem = new javafx.scene.control.MenuItem(
                    h.session.pinned ? "取消置顶" : "置顶");
            pinItem.setOnAction(e -> { manager.toggleSessionPinned(h); refresh(); });
            javafx.scene.control.MenuItem archiveItem = new javafx.scene.control.MenuItem(
                    h.session.archived ? "取消归档" : "归档");
            archiveItem.setOnAction(e -> { manager.toggleSessionArchived(h); refresh(); });
            javafx.scene.control.MenuItem renameItem = new javafx.scene.control.MenuItem("重命名");
            renameItem.setOnAction(e -> doRename(h));
            javafx.scene.control.MenuItem deleteItem = new javafx.scene.control.MenuItem("删除");
            deleteItem.setOnAction(e -> doDelete(h));
            menu.getItems().addAll(pinItem, archiveItem, renameItem, deleteItem);
            setContextMenu(menu);

            VBox cellBox = new VBox(2);
            cellBox.maxWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                    () -> getWidth() - getInsets().getLeft() - getInsets().getRight() - 4,
                    widthProperty(), insetsProperty())); // 须依赖 insetsProperty 重算：CSS 异步应用，updateItem 绑定时刻 getInsets 恒为 0，快照（subtract 双精度）会永久漏抵消 padding、横向滚动条仍出现
            cellBox.getChildren().add(box);
            String summary = lastSummary(h);
            if (summary != null) {
                Label sum = new Label(summary);
                sum.getStyleClass().add("cell-summary");
                sum.setTextOverrun(OverrunStyle.ELLIPSIS);
                sum.setMinWidth(0);
                cellBox.getChildren().add(sum);
            }
            setGraphic(cellBox);
        }

        /** 状态变化时原地更新本 cell 圆点：不重建标题/摘要/时间，也不打断滚动与悬停 */
        private void refreshStatus() {
            SessionHandle h = getItem();
            if (statusDot == null || h == null) return;
            StatusDot.update(statusDot, h.running, h.askPending, h.failed, h.unreadDone);
        }
    }

    /** 重命名弹窗（复用原右键菜单逻辑） */
    private void doRename(SessionHandle h) {
        TextInputDialog d = new TextInputDialog(h.title);
        d.setTitle("重命名会话");
        d.setHeaderText("输入新标题");
        d.getDialogPane().setGraphic(null); // 去掉叹号圆圈图标（同需求 6 精简处理）
        Theme.style(d); // 弹窗深色
        d.showAndWait().ifPresent(t -> manager.renameSession(h, t));
    }

    /** 删除会话：点击 ✕ 直接删除，不再弹窗确认（需求变更） */
    private void doDelete(SessionHandle h) {
        final String id = h.id;
        pendingDeleteIds.add(id);
        if (undoMenu != null) undoMenu.hide();
        final ContextMenu menu = new ContextMenu();
        MenuItem undo = new MenuItem("已删除「" + (h.title == null ? "新会话" : h.title) + "」· 5 秒内点击撤销");
        undo.setOnAction(e -> undoDelete(id));
        menu.getItems().add(undo);
        undoMenu = menu;
        PauseTransition pt = new PauseTransition(javafx.util.Duration.seconds(5));
        pt.setOnFinished(e -> finishDelete(id, h));
        pendingDeleteTimers.put(id, pt);
        refresh();
        // 撤销条锚在列表底部；定时结束自动关闭。
        if (getScene() != null && getScene().getWindow() != null) {
            javafx.geometry.Bounds b = localToScreen(getBoundsInLocal());
            if (b != null) menu.show(getScene().getWindow(), b.getMinX() + 14, b.getMaxY() - 44);
        }
        pt.playFromStart();
    }

    private void undoDelete(String id) {
        PauseTransition pt = pendingDeleteTimers.remove(id);
        if (pt != null) pt.stop();
        pendingDeleteIds.remove(id);
        if (undoMenu != null) undoMenu.hide();
        refresh();
    }

    /** 缓冲期满：此时才真正销毁运行线程/落盘文件并联动清页签；若会话已被其它路径删除则只清理 UI。 */
    private void finishDelete(String id, SessionHandle h) {
        if (!pendingDeleteIds.remove(id)) return;
        pendingDeleteTimers.remove(id);
        if (undoMenu != null) undoMenu.hide();
        if (!h.deleted) {
            manager.deleteSession(h);
            onDeleted.accept(h); // 页签联动清理（MainWindow.removeTabById）
        }
        refresh();
    }

    /** 最后一条非 TOOL 消息的创建时间戳（毫秒；无消息/全 TOOL/旧数据 → 0） */
    private long lastMessageTs(SessionHandle h) {
        if (h.session == null || h.session.messages == null) return 0L;
        List<Message> msgs = new ArrayList<Message>(h.session.messages); // 防御性拷贝（同 lastSummary）
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Message m = msgs.get(i);
            if (m.role == Message.Role.TOOL) continue;
            return m.ts;
        }
        return 0L;
    }

    /** 摘要：最后一条非 TOOL 角色且非空 content 的消息，前 40 字；无消息/全 TOOL/空 content → null（不显示行） */
    private String lastSummary(SessionHandle h) {
        if (h.session == null || h.session.messages == null) return null;
        int size = h.session.messages.size();
        Message tail = null;
        try { if (size > 0) tail = h.session.messages.get(size - 1); } catch (RuntimeException ignored) { }
        String stamp = size + ":" + (tail == null ? "" : System.identityHashCode(tail) + ":"
                + (tail.content == null ? -1 : tail.content.length()));
        if (stamp.equals(h.sidebarSummaryStamp)) return h.sidebarSummary;
        // 防御性拷贝：FX 线程遍历时 agent 工作线程可能正在写 messages（普通 ArrayList 非线程安全）
        List<Message> msgs = new ArrayList<Message>(h.session.messages);
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Message m = msgs.get(i);
            if (m.role == Message.Role.TOOL) continue;
            if (m.content == null || m.content.trim().isEmpty()) continue;
            String text = m.content.replace('\n', ' ').replace('\r', ' ').trim();
            String summary = text.length() > 40 ? text.substring(0, 40) + "..." : text;
            h.sidebarSummary = summary;
            h.sidebarSummarySize = size;
            h.sidebarSummaryStamp = stamp;
            return summary;
        }
        h.sidebarSummary = null;
        h.sidebarSummarySize = size;
        h.sidebarSummaryStamp = stamp;
        return null;
    }
}
