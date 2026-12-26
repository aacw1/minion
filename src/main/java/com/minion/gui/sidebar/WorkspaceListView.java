package com.minion.gui.sidebar;

import com.minion.core.config.WorkspaceConfig;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.config.WorkspacePaths;
import com.minion.gui.dialog.WorkspaceFormDialog;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.Tooltip;
import javafx.scene.Node;
import javafx.scene.shape.SVGPath;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;

import java.util.Optional;

/** 左侧工作空间列表：单击切换；悬停显示操作小按钮（修改/删除，重命名并入修改弹窗）；拖拽排序；顶部"新建"按钮由 MainWindow 放置 */
public class WorkspaceListView extends ListView<String> {

    private final SessionManager manager;
    private final WorkspaceManager workspaces;

    public WorkspaceListView(SessionManager manager) {
        this.manager = manager;
        this.workspaces = manager.workspaces();
        setCellFactory(v -> new WsCell());
        setFixedCellSize(WorkspaceSidebarMetrics.ROW_HEIGHT);
        setMinHeight(0); // 高度由 MainWindow 的黄金比例绑定决定，允许收缩不撑破布局
        setOnMouseClicked(e -> {
            // 悬停按钮（⚙/✕）的点击会冒泡到此 handler：跳过切换，避免误清空聊天区（按钮事件已由按钮自身处理）
            if (isHoverButton(e.getTarget())) return;
            String name = getSelectionModel().getSelectedItem();
            if (name != null && e.getClickCount() == 1) manager.switchWorkspace(name);
        });
        setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER
                    || e.getCode() == javafx.scene.input.KeyCode.SPACE) {
                String name = getSelectionModel().getSelectedItem();
                if (name != null) {
                    e.consume();
                    manager.switchWorkspace(name);
                }
            }
        });
        Platform.runLater(() -> refresh()); // 初始列表（loadWorkspaceContexts 无 Listener 通知）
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
            getItems().clear();
            for (WorkspaceConfig w : workspaces.list()) getItems().add(w.workSpaceName);
            getSelectionModel().select(workspaces.currentName());
        });
    }

    private class WsCell extends ListCell<String> {
        @Override protected void updateItem(String name, boolean empty) {
            super.updateItem(name, empty);
            if (empty || name == null) {
                setGraphic(null);
                setText(null);
                return;
            }
            Label nameLabel = new Label(name);
            nameLabel.getStyleClass().add("cell-text");
            nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
            nameLabel.setMinWidth(0); // 允许收缩至省略号：长名称不再撑出横向滚动条（悬停 ⚙/✕ 按钮不被挤出）
            // v3：所有行左侧预留圆点位；当前项显示珊瑚圆点 + 「当前」pill，含义不再靠猜。
            boolean current = name.equals(workspaces.currentName());
            SVGPath dot = IconFactory.dot();
            IconFactory.size(dot, 7);
            dot.getStyleClass().add("ws-dot");
            dot.setOpacity(current ? 1 : 0);
            Label currentPill = null;
            if (current) {
                currentPill = new Label("当前");
                currentPill.getStyleClass().add("ws-pill");
            }
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);

            // 悬停操作按钮（需求：不用右键，鼠标放上去才显示）
            HBox btns = new HBox(4);
            SVGPath editIcon = IconFactory.edit();
            IconFactory.size(editIcon, 13);
            Button editBtn = new Button();
            editBtn.setGraphic(editIcon);
            editBtn.getStyleClass().add("btn-cell");
            editBtn.setTooltip(new Tooltip("修改"));
            editBtn.setOnAction(e -> doEdit(name));
            SVGPath delIcon = IconFactory.delete(); // 删除（垃圾桶）
            IconFactory.size(delIcon, 13);
            Button delBtn = new Button();
            delBtn.setGraphic(delIcon);
            delBtn.getStyleClass().add("btn-cell");
            delBtn.setTooltip(new Tooltip("删除"));
            delBtn.setOnAction(e -> doDelete(name));
            btns.getChildren().addAll(editBtn, delBtn);
            btns.setVisible(false);
            btns.setManaged(false);
            final Label pill = currentPill;
            setOnMouseEntered(e -> {
                btns.setVisible(true);
                btns.setManaged(true);
                if (pill != null) { pill.setVisible(false); pill.setManaged(false); } // 操作按钮在原 pill 位置出现，不挤标题
            });
            setOnMouseExited(e -> {
                btns.setVisible(false);
                btns.setManaged(false);
                if (pill != null) { pill.setVisible(true); pill.setManaged(true); }
            });

            HBox row = new HBox(7);
            // 行宽绑定 cell 宽：内容超出即截断，根除横向滚动条（须依赖 insetsProperty 重算：
            // CSS 异步应用，updateItem 绑定时刻 getInsets 恒为 0，快照会永久漏抵消 padding，同 SessionCell 修法）
            row.maxWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                    () -> getWidth() - getInsets().getLeft() - getInsets().getRight() - 4,
                    widthProperty(), insetsProperty()));
            row.getChildren().addAll(dot, nameLabel);
            if (currentPill != null) row.getChildren().add(currentPill);
            row.getChildren().addAll(spacer, btns);
            setGraphic(row);

            // 拖拽排序：拖起携带工作空间名，drop 到目标 cell 位置
            setOnDragDetected(e -> {
                if (isEmpty()) return;
                javafx.scene.input.Dragboard db = startDragAndDrop(javafx.scene.input.TransferMode.MOVE);
                javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                cc.putString(name);
                db.setContent(cc);
                e.consume();
            });
            setOnDragOver(e -> {
                if (e.getGestureSource() == this) return; // 仅跳过拖起源自身（原条件写反导致所有目标拒绝 drop）
                e.acceptTransferModes(javafx.scene.input.TransferMode.MOVE);
                e.consume();
            });
            setOnDragDropped(e -> {
                String dragged = e.getDragboard().getString();
                if (dragged != null && !dragged.equals(name)) {
                    manager.moveWorkspace(dragged, getIndex()); // 排序持久化；不触发内容切换通知
                    refresh();
                }
                e.setDropCompleted(true); // JavaFX 8 DragEvent API：通知拖起源 drop 已处理（简报中的 setDropHandled 不存在）
                e.consume();
            });
        }
    }

    /** 修改工作空间：表单与新建共用，名称可改（重命名会迁移会话目录） */
    private void doEdit(String name) {
        WorkspaceConfig w = workspaces.get(name);
        java.util.List<String> existing = new java.util.ArrayList<String>();
        for (WorkspaceConfig other : workspaces.list()) {
            if (!name.equals(other.workSpaceName)) existing.add(other.workSpaceName);
        }
        WorkspaceFormDialog d = new WorkspaceFormDialog("修改工作空间",
                "工作空间「" + name + "」", w, existing);
        Optional<WorkspaceConfig> r = d.showAndWait();
        if (!r.isPresent()) return;
        WorkspaceConfig v = r.get();
        // 提交前统一校验两个路径（core 同样会拒绝）：先校验再改名，避免「改名成功而更新失败」的半改状态
        if (!WorkspacePaths.isExistingDir(v.workDir, null)) {
            error("修改失败", "项目路径必须是已存在的文件夹（不能为空）");
            return;
        }
        if (v.projectSkillsDir != null && !v.projectSkillsDir.trim().isEmpty()
                && !WorkspacePaths.isExistingDir(v.projectSkillsDir, v.workDir)) {
            error("修改失败", "项目级技能路径必须是已存在的文件夹");
            return;
        }
        if (v.projectMd != null && !v.projectMd.trim().isEmpty()
                && !WorkspacePaths.isExistingFile(v.projectMd, v.workDir)) {
            error("修改失败", "项目主说明文件必须是已存在的文件（不能是文件夹或不存在的路径）");
            return;
        }
        if (!v.workSpaceName.equals(name) && !manager.renameWorkspace(name, v.workSpaceName)) {
            error("重命名失败", "名称非法或已存在");
            return;
        }
        if (!manager.updateWorkspace(v.workSpaceName, v.workDir, v.projectMd, v.projectSkillsDir)) {
            error("修改失败", "路径不合法：项目路径须为已存在文件夹、主说明文件须为已存在文件、"
                    + "技能路径须为已存在文件夹（后两项留空视为合法）");
        }
    }

    private void doDelete(String name) {
        Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                "删除工作空间「" + name + "」？其下所有会话与 " + "session/" + name + "/ 目录将一并删除。",
                ButtonType.OK, ButtonType.CANCEL);
        a.setTitle("删除工作空间");
        a.setHeaderText(null);                 // 去掉左边的"确认"文字（header 行移除 → 弹窗高度减一行）
        a.getDialogPane().setGraphic(null);    // 去掉叹号圆圈图标
        a.getDialogPane().getStyleClass().add("dialog-exit"); // 正文居中
        Theme.style(a); // 弹窗深色
        Optional<ButtonType> r = a.showAndWait();
        if (r.isPresent() && r.get() == ButtonType.OK) {
            if (!manager.deleteWorkspace(name)) {
                error("删除失败", "工作空间不存在或已被删除");
            }
            refresh();
        }
    }

    private void error(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR, msg, ButtonType.OK);
        a.setTitle(title);
        Theme.style(a); // 弹窗深色
        a.showAndWait();
    }
}
