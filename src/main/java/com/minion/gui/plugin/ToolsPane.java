package com.minion.gui.plugin;

import com.minion.core.tools.plugin.DbPlugin;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.ssh.SshPlugin;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置窗「工具」页：每个可插拔工具一行 = 启用开关 + 显示名 + 状态文案 + 该工具专属配置入口。
 * 行顺序由 ToolPluginManager 决定（excel 第一行、docx 第二行，其后三个数据库 + ssh）；每行控件不同，
 * 故用 VBox 直接拼装而非 ListView。
 * 启用开关与数据源下拉改动即落 tools.json —— 生效由 ToolRegistry 的 gate 在下一轮 schemas() 判定
 * （拉模式），本页不需要通知任何会话。
 * 缺关键配置（数据库无数据源/ssh 无连接）时「启用」置灰（canEnable），先配置后启用。
 */
public class ToolsPane {

    /** 顶部提示（用户确认口径）：无关工具会增加工具定义、干扰模型选择 → 降低任务成功率 */
    static final String TOP_HINT_TEXT = "提示：尽量只开启当前任务需要的工具。开启与任务无关的工具"
            + "（如 Excel、Word）会增加工具定义，容易使模型回复出现循环，任务无法继续。";

    private final ToolPluginManager plugins;
    private final Window owner;
    private final VBox root = new VBox(10);
    private final List<Row> rows = new ArrayList<Row>();
    /** refresh 期间抑制 ComboBox/CheckBox 的 onAction 回环 */
    private boolean updating;

    /** 一行的可变控件（刷新时更新状态文案、开关与下拉框） */
    private static class Row {
        final ToolPlugin plugin;
        final Label status = new Label();
        final CheckBox enabled = new CheckBox("启用");
        final String cannotEnableTip;         // 置灰原因（悬停显示）
        DbPlugin db;                          // 数据库插件行才有
        SshPlugin ssh;                        // ssh 插件行才有
        ComboBox<String> sources;             // 数据库/ssh 行才有（当前选中下拉）

        Row(ToolPlugin plugin, String cannotEnableTip) {
            this.plugin = plugin;
            this.cannotEnableTip = cannotEnableTip;
        }
    }

    /** 设置窗调用入口；plugins 为 null（未装配的异常路径）返回提示页 */
    public static Node build(ToolPluginManager plugins, Window owner) {
        if (plugins == null) {
            VBox empty = new VBox(10);
            empty.setPadding(new Insets(10));
            Label tip = new Label("工具管理器未装配");
            tip.getStyleClass().add("msg-thinking");
            empty.getChildren().add(tip);
            return empty;
        }
        final ToolsPane pane = new ToolsPane(plugins, owner);
        pane.layout();
        // 变更监听：刷新面板的唯一途径（含后台线程落盘如测试连接、数据源管理弹窗改动）。
        // 设置窗关闭后 root 脱离场景 → 自注销，防每次打开设置窗累积一个面板引用；
        // 监听仅用于 GUI 刷新，不参与工具生效链路
        final Runnable[] self = new Runnable[1];
        self[0] = new Runnable() {
            @Override public void run() {
                Platform.runLater(new Runnable() {
                    @Override public void run() {
                        if (pane.root.getScene() == null) {
                            plugins.removeListener(self[0]);
                            return;
                        }
                        pane.refresh();
                    }
                });
            }
        };
        plugins.addListener(self[0]);
        return pane.root;
    }

    private ToolsPane(ToolPluginManager plugins, Window owner) {
        this.plugins = plugins;
        this.owner = owner;
    }

    private void layout() {
        root.setPadding(PluginUi.padding());
        // 页顶部提示：所有工具行之上，静态展示、不可关闭；不参与开关/落盘/刷新
        Label topHint = new Label(TOP_HINT_TEXT);
        topHint.getStyleClass().add("tools-hint");
        topHint.setWrapText(true);
        topHint.setMaxWidth(Double.MAX_VALUE); // 铺满内容区：窄窗口时按宽度换行，不截断
        root.getChildren().add(topHint);
        for (ToolPlugin p : plugins.plugins()) {
            DbPlugin db = plugins.dbPlugin(p.id());
            // 置灰原因（悬停提示）：数据库行需先有数据源；ssh 行需先有连接；excel/docx 行无前置配置
            final String tip;
            if (db != null) {
                tip = "需先在「数据源管理」新建数据源才能启用";
            } else if (p instanceof SshPlugin) {
                tip = "需先在「连接管理」新建连接才能启用";
            } else {
                tip = "";
            }
            final Row row = new Row(p, tip);

            Label name = new Label(p.displayName());
            name.setMinWidth(100);
            name.setPrefWidth(100);
            row.status.getStyleClass().add("msg-thinking");

            row.enabled.setSelected(p.enabled());
            row.enabled.setOnAction(e -> {
                if (updating) return;
                // 只改状态：落盘触发的 listener 会刷新本行（去掉重复的同步 refresh）
                plugins.setEnabled(row.plugin.id(), row.enabled.isSelected());
            });

            HBox configArea = new HBox(8);
            if (db != null) {
                row.db = db;
                row.sources = new ComboBox<String>();
                row.sources.setPrefWidth(180);
                row.sources.setPromptText("（无数据源）");
                row.sources.setOnAction(e -> {
                    if (updating) return;
                    String v = row.sources.getValue();
                    if (v != null) row.db.setCurrent(v);   // 落盘 → 全局会话下一轮生效（listener 负责刷行）
                });
                Button manage = ghost("数据源管理");
                manage.setOnAction(e -> DataSourceDialog.show(owner, plugins, row.db));
                configArea.getChildren().addAll(row.sources, manage);
            } else if ("ssh".equals(p.id())) {
                row.ssh = (SshPlugin) p;
                row.sources = new ComboBox<String>();
                row.sources.setPrefWidth(180);
                row.sources.setPromptText("（无连接）");
                row.sources.setOnAction(e -> {
                    if (updating) return;
                    String v = row.sources.getValue();
                    if (v != null) row.ssh.setCurrent(v);   // 落盘 → 全局会话下一轮生效（listener 负责刷行）
                });
                Button manage = ghost("连接管理");
                manage.setOnAction(e -> SshConnectionsDialog.show(owner, plugins, row.ssh));
                configArea.getChildren().addAll(row.sources, manage);
            }

            // 启用开关第一列（最左）；数据库/ssh 行状态列恒空——当前选中/（无连接）均由下拉框表达
            HBox line = new HBox(8, row.enabled, name, row.status, configArea);
            HBox.setHgrow(row.status, Priority.ALWAYS);
            line.setPadding(new Insets(4, 0, 4, 0));
            rows.add(row);
            root.getChildren().add(line);
        }
        refresh();
    }

    /** 按插件当前状态刷新各行（状态文案 / 开关可用性 / 下拉框内容与选中值） */
    private void refresh() {
        updating = true;
        try {
            for (Row row : rows) {
                row.status.setText(row.plugin.statusText());
                // 缺关键配置（无数据源/无连接）→ 置灰不可勾选，悬停说明原因
                boolean canEnable = row.plugin.canEnable();
                row.enabled.setDisable(!canEnable);
                row.enabled.setTooltip(canEnable ? null : new javafx.scene.control.Tooltip(row.cannotEnableTip));
                if (row.plugin.enabled() && !canEnable) {
                    // 已启用却把配置清空（数据源/连接删光）→ 自动停用；落盘通知再来一轮即稳定
                    row.plugin.setEnabled(false);
                }
                row.enabled.setSelected(row.plugin.enabled());
                if (row.db != null || row.ssh != null) {
                    final List<String> names = row.db != null
                            ? row.db.dataSourceNames() : row.ssh.connectionNames();
                    final String current = row.db != null
                            ? row.db.config().current : row.ssh.config().current;
                    row.sources.getItems().setAll(names);
                    row.sources.setDisable(names.isEmpty());
                    row.sources.setValue(names.contains(current) ? current : null);
                }
            }
        } finally {
            updating = false;
        }
    }

    private static Button ghost(String text) {
        Button b = new Button(text);
        b.getStyleClass().add("btn-ghost");
        return b;
    }
}
