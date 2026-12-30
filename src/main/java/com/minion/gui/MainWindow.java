package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.WorkspaceConfig;
import com.minion.gui.chat.ChatView;
import com.minion.gui.chat.ActivityPane;
import com.minion.gui.chat.TodoProgressPane;
import com.minion.gui.dialog.ConfirmSheet;
import com.minion.gui.dialog.SettingsDialog;
import com.minion.gui.dialog.WorkspaceFormDialog;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.input.InputView;
import com.minion.gui.session.AutoScrollPolicy;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.session.ViewCache;
import com.minion.gui.sidebar.SessionListView;
import com.minion.gui.sidebar.WorkspaceListView;
import com.minion.gui.sidebar.WorkspaceSidebarMetrics;
import com.minion.gui.theme.Theme;
import com.minion.gui.theme.UiFonts;
import javafx.application.Platform;
import javafx.animation.PauseTransition;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.DoubleBinding;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.CacheHint;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntSupplier;

/** 主窗口：自绘标题栏（无边框）/ 左侧固定 286px 侧栏（上会话下工作空间）/ 右侧（页签栏 + 消息区 + 输入区），GridPane 固定分栏不可拖拽 */
public class MainWindow {

    /** 侧栏固定宽度（v3：与效果稿对齐，主区随之多出 6px） */
    private static final double SIDEBAR_WIDTH = 286;

    private final Stage stage;
    private final SessionManager manager;
    private final TabPane tabs = new TabPane();
    private SessionListView sessionList;
    private ChatView chatView;
    private ScrollPane chatScroll;
    private final AutoScrollPolicy policy = new AutoScrollPolicy();
    /** 会话视图缓存（key = 会话 id，LRU 上限 4）：切页签不重建消息区，只增量重放新事件；
     *  删除会话/切工作空间清理。淘汰/删除/清空时回调解绑（bind(false)），否则被淘汰视图仍持有事件监听器（P1-6） */
    private final ViewCache<ChatView> viewCache = new ViewCache<ChatView>(
            new java.util.function.Consumer<ChatView>() {
                @Override public void accept(ChatView v) { v.bind(false); }
            });
    /** 无活动会话时的空白占位（clearChatPane 后 setContent 用；视图内容保留在缓存中不销毁） */
    private final Region placeholder = new Region();
    private InputView inputView;
    /** 无工作空间时的正文空状态（workspaces 为空才挂载；输入区同时隐藏） */
    private EmptyWorkspaceView emptyWorkspaceView;
    /** 侧栏会话「新建」按钮：无工作空间时禁用（点击会 createSession 返回 null） */
    private Button newSessionBtn;
    /** 新建按钮的两种 Tooltip（缓存复用：applyWorkspaceAvailability 会被反复调用，不能每次 new） */
    private Tooltip tipNewSession;
    private Tooltip tipNeedWorkspace;
    private Label sessionEmptyHint;
    private Label wsEmptyHint;
    /** 后台恢复历史未结束：侧栏空提示显示“正在恢复”而非“暂无会话”。 */
    private boolean restoringSessions;
    private boolean restoreErrorShown;
    /** 工作空间列表提升为字段：空提示与刷新共用 */
    private WorkspaceListView wsList;
    /** 运行状态指示器（v3：正文列左缘底部 Dock 胶囊 + 已用时；仅当前激活会话运行时显示） */
    private RunningIndicator runningIndicator;
    private ActivityPane activityPane;
    private TodoProgressPane todoPane;
    private Button activityButton;
    private Button jumpBottomButton;
    /** 指示器当前归属的会话（FX 线程）：用户点选会话后立即切换，不等 ChatView 异步绑定完成。
     *  running/压缩/重试/停止/等待等状态都从该句柄读取，避免 A 的运行态显示在 B 的视图上。 */
    private SessionHandle indicatorSession;
    private TitleBar titleBar; // 自绘标题栏（openSettings 刷新顶部模型名用）
    private HBox tabsBar; // 右侧顶部页签栏（无会话时整行隐藏）
    private Label tabsWorkspaceLabel; // 页签栏右侧的当前工作空间（静态面包屑）
    /** 已打开会话 id 集合：页签存在性的唯一权威（页签 ⇔ openedIds 含 id）；切工作空间保留 */
    private final Set<String> openedIds = new HashSet<String>();

    public MainWindow(Stage stage, SessionManager manager) {
        this.stage = stage;
        this.manager = manager;
    }

    public void show() {
        stage.setTitle("minion");
        stage.initStyle(StageStyle.UNDECORATED); // 需求 1：隐藏系统标题栏
        stage.setMinWidth(960);
        stage.setMinHeight(640);

        // 初始尺寸钳制到屏幕可视范围：无边框窗口没有系统窗口管理器的「缩到屏内」钳制，
        // 而窗口按场景首选尺寸打开（侧栏两个 ListView 各 ~400px，总高常超 900px），
        // 小屏上会把顶部标题栏和底部输入框顶出屏幕；故首次显示前显式设尺寸
        Rectangle2D vb = Screen.getPrimary().getVisualBounds();
        stage.setWidth(Math.min(1280, vb.getWidth() - 40));
        stage.setHeight(Math.min(760, vb.getHeight() - 40));
        stage.setMinWidth(Math.min(960, vb.getWidth() - 40));
        stage.setMinHeight(Math.min(640, vb.getHeight() - 40));

        // 根容器：AnchorPane 承载内容 + 8 个缩放区域（ResizeHelper 覆盖在边缘）
        AnchorPane frame = new AnchorPane();
        BorderPane root = new BorderPane();
        root.getStyleClass().add("root");
        // JavaFX 8 的 CSS 字体列表不会逐项回退：按已安装字体解析后写行内样式（Win7 无 YaHei UI）
        UiFonts.apply(root);
        AnchorPane.setTopAnchor(root, 0.0);
        AnchorPane.setBottomAnchor(root, 0.0);
        AnchorPane.setLeftAnchor(root, 0.0);
        AnchorPane.setRightAnchor(root, 0.0);
        frame.getChildren().add(root);

        // 自绘标题栏：品牌 / 模型 pill / 留白 / ⚙ / 窗口按钮（模型 pill 静态展示，切换仍走设置）
        Label modelLabel = new Label(modelLabelText());
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.SELECTED_TAB);
        // 需求：标题栏页签点击激活对应会话（userData 存会话 id）；跨工作空间的页签点击先自动切回该空间
        tabs.getSelectionModel().selectedItemProperty().addListener((obs, ov, nv) -> {
            if (nv == null) return;
            Object id = nv.getUserData();
            if (id == null) return;
            // JavaFX 8 幽灵选中防御：TabPaneSkin 移除页签时执行 clearSelection()+select(旧选中项)，
            // 旧选中项已不在 tabs 列表 → SingleSelectionModel 走 setSelectedItem 分支产生幽灵选中，
            // 若不拦截会 activateSession 已关闭会话 → onSessionActivated 复活页签（点 X 关不掉）
            if (!tabs.getTabs().contains(nv)) return;
            SessionHandle h = manager.findSession((String) id); // 跨所有工作空间查找
            if (h == null) return; // 已删会话的残留页签（理论上 onSessionDeleted 已清理）：忽略
            // 先切指示器归属：页签点击的视图切换是异步的，不能等 ChatView 绑定完才隐藏上一会话的加载态
            bindIndicator(h);
            if (!h.workspaceName.equals(manager.workspaces().currentName())) {
                manager.switchWorkspace(h.workspaceName); // 页签与工作空间无关：自动切回所属空间
            }
            manager.activateSession(h); // deleted/空间守卫由 activateSession 内部处理
        });
        // 已选中的页签再点一次不会触发 selectedItem 变化；补这一层，让点击当前页签也能清掉绿色完成提示。
        tabs.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, e -> {
            Tab selected = tabs.getSelectionModel().getSelectedItem();
            if (selected == null || selected.getUserData() == null) return;
            SessionHandle h = manager.findSession((String) selected.getUserData());
            if (h != null) manager.activateSession(h);
        });
        titleBar = new TitleBar(stage, modelLabel, this::openSettings, this::confirmClose);
        root.setTop(titleBar);

        // 左侧固定宽度侧栏：会话区 61.8% / 工作空间区 38.2% 的黄金比例（扣除 padding 与区块间距后），
        // 工作空间按整行取整（默认 1280×760 下 6 行），工作空间少时留白、超出后列表内滚动
        VBox sidebar = new VBox(2);
        sidebar.getStyleClass().add("panel");
        sidebar.setMinWidth(SIDEBAR_WIDTH);
        sidebar.setPrefWidth(SIDEBAR_WIDTH);
        sidebar.setMaxWidth(SIDEBAR_WIDTH);
        sessionList = new SessionListView(manager,
                h -> {
                    removeTabById(h.id);
                    openedIds.remove(h.id); // 删除会话：打开标记一并清除
                    viewCache.remove(h.id); // 删除会话：缓存视图一并释放
                    if (chatView != null && chatView.handle() == h) clearChatPane();
                    if (indicatorSession == h) resetIndicator(); // 指示器归属被删会话：立即复位，防残留
                    sessionList.refresh();
                    refreshSidebarHints();
                },
                this::bindIndicator); // 点击会话行：先切指示器归属，再异步加载视图
        Label sessionTitle = new Label("会话");
        sessionTitle.getStyleClass().add("section-title");
        Region sessionSpacer = new Region();
        HBox.setHgrow(sessionSpacer, Priority.ALWAYS);
        javafx.scene.control.TextField sessionSearch = new javafx.scene.control.TextField();
        sessionSearch.setPromptText("搜索会话…");
        sessionSearch.getStyleClass().add("session-search");
        sessionSearch.setVisible(false);
        sessionSearch.setManaged(false);
        sessionSearch.setMinWidth(0);
        HBox.setHgrow(sessionSearch, Priority.ALWAYS);
        Button sessionSearchBtn = new Button();
        SVGPath searchIcon = IconFactory.search();
        IconFactory.size(searchIcon, 14);
        sessionSearchBtn.setGraphic(searchIcon);
        sessionSearchBtn.getStyleClass().add("sb-tool");
        sessionSearchBtn.setFocusTraversable(false); // 仅指针交互：否则进入软件时首焦点落此按钮，:focused 画橙色红框
        sessionSearchBtn.setTooltip(new Tooltip("搜索会话"));
        sessionSearchBtn.setAccessibleText("搜索会话");
        Button sessionViewBtn = new Button();
        SVGPath viewIcon = IconFactory.view();
        IconFactory.size(viewIcon, 14);
        sessionViewBtn.setGraphic(viewIcon);
        sessionViewBtn.getStyleClass().add("sb-tool");
        sessionViewBtn.setFocusTraversable(false); // 仅指针交互：同搜索按钮，避免点击/重排后残留焦点框
        Tooltip viewTip = new Tooltip("点击显示归档");
        sessionViewBtn.setTooltip(viewTip);
        sessionViewBtn.setAccessibleText("点击显示归档");
        SVGPath newSessionIcon = IconFactory.plus();
        IconFactory.size(newSessionIcon, 14);
        newSessionBtn = new Button();
        newSessionBtn.setGraphic(newSessionIcon);
        newSessionBtn.getStyleClass().add("sb-add");
        newSessionBtn.setFocusTraversable(false); // 仅指针交互：同侧栏工具按钮，避免焦点框残留
        newSessionBtn.setTooltip(new Tooltip("新建会话"));
        newSessionBtn.setOnAction(e -> onNewSession());
        HBox sessionHeader = new HBox(5, sessionTitle, sessionSearch, sessionSpacer,
                sessionSearchBtn, sessionViewBtn, newSessionBtn);
        sessionHeader.setAlignment(Pos.CENTER_LEFT);
        sessionHeader.getStyleClass().add("sb-header");
        sessionEmptyHint = new Label("暂无会话");
        sessionEmptyHint.getStyleClass().add("sb-empty");
        sessionEmptyHint.setMouseTransparent(true);
        sessionEmptyHint.setVisible(false);
        StackPane sessionStack = new StackPane(sessionList, sessionEmptyHint);
        StackPane.setAlignment(sessionEmptyHint, Pos.TOP_LEFT);
        VBox.setVgrow(sessionStack, Priority.ALWAYS); // 原 sessionList 的 vgrow 移交 StackPane：会话区仍铺满侧栏上部
        sessionSearch.textProperty().addListener((obs, ov, nv) -> {
            if (sessionList != null) sessionList.setFilter(nv);
            Platform.runLater(() -> {
                if (sessionEmptyHint == null || sessionList == null) return;
                if (nv != null && !nv.trim().isEmpty()) {
                    boolean none = sessionList.getItems().isEmpty();
                    sessionEmptyHint.setText("无匹配会话");
                    sessionEmptyHint.setVisible(none);
                } else {
                    refreshSidebarHints();
                }
            });
        });
        final Runnable closeSessionSearch = () -> {
            sessionSearch.clear();
            sessionSearch.setVisible(false);
            sessionSearch.setManaged(false);
            sessionSearchBtn.setVisible(true);
            sessionSearchBtn.setManaged(true);
            sessionTitle.setVisible(true);
            sessionTitle.setManaged(true);
        };
        sessionSearchBtn.setOnAction(e -> {
            sessionTitle.setVisible(false);
            sessionTitle.setManaged(false);
            sessionSearchBtn.setVisible(false);
            sessionSearchBtn.setManaged(false);
            sessionSearch.setVisible(true);
            sessionSearch.setManaged(true);
            sessionSearch.requestFocus();
        });
        sessionSearch.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ESCAPE) {
                closeSessionSearch.run();
                e.consume();
            }
        });
        sessionSearch.focusedProperty().addListener((obs, was, focused) -> {
            if (!focused && sessionSearch.getText().trim().isEmpty()) closeSessionSearch.run();
        });
        sessionViewBtn.setOnAction(e -> {
            if (sessionList == null) return;
            boolean show = !sessionList.isShowArchived();
            sessionList.setShowArchived(show);
            sessionViewBtn.getStyleClass().remove("active");
            if (show) sessionViewBtn.getStyleClass().add("active");
            String text = show ? "点击隐藏归档" : "点击显示归档";
            viewTip.setText(text);
            sessionViewBtn.setAccessibleText(text);
        });
        VBox sessionBox = new VBox(6, sessionHeader, sessionStack);
        VBox.setVgrow(sessionBox, Priority.ALWAYS);
        wsList = new WorkspaceListView(manager);
        Label wsTitle = new Label("工作空间");
        wsTitle.getStyleClass().add("section-title");
        Region wsSpacer = new Region();
        HBox.setHgrow(wsSpacer, Priority.ALWAYS);
        SVGPath newWsIcon = IconFactory.plus();
        IconFactory.size(newWsIcon, 14);
        Button newWs = new Button();
        newWs.setGraphic(newWsIcon);
        newWs.getStyleClass().add("sb-add");
        newWs.setFocusTraversable(false); // 仅指针交互：同新建会话按钮，避免焦点框残留
        newWs.setTooltip(new Tooltip("新建工作空间"));
        newWs.setOnAction(e -> onNewWorkspace(wsList));
        HBox wsHeader = new HBox(7, wsTitle, wsSpacer, newWs);
        wsHeader.setAlignment(Pos.CENTER_LEFT);
        wsHeader.getStyleClass().add("sb-header");
        wsEmptyHint = new Label("暂无工作空间");
        wsEmptyHint.getStyleClass().add("sb-empty");
        wsEmptyHint.setMouseTransparent(true);
        wsEmptyHint.setVisible(false);
        StackPane wsStack = new StackPane(wsList, wsEmptyHint);
        StackPane.setAlignment(wsEmptyHint, Pos.TOP_LEFT);
        VBox wsBox = new VBox(6, wsHeader, wsStack);
        // 工作空间列表高度绑定侧栏实时高度：可用高度 × 0.382 换算成整行数，会话区（vgrow=ALWAYS）吃剩余高度。
        // 绑定依赖 items：空列表仍按 1 行占位（空态提示叠加其上），非空时固定占黄金份额。
        DoubleBinding wsListHeight = Bindings.createDoubleBinding(
                () -> WorkspaceSidebarMetrics.goldenListHeight(
                        Math.max(0, sidebar.getHeight() - sidebar.getInsets().getTop()
                                - sidebar.getInsets().getBottom() - sidebar.getSpacing()),
                        wsList.getItems().size()),
                sidebar.heightProperty(), sidebar.insetsProperty(), sidebar.spacingProperty(), wsList.getItems());
        wsList.prefHeightProperty().bind(wsListHeight);
        wsList.minHeightProperty().bind(wsListHeight);
        wsList.maxHeightProperty().bind(wsListHeight);
        sidebar.getChildren().setAll(sessionBox, wsBox);

        // 右侧：页签栏（会话 Tab）+ 消息区（ChatView）+ 输入区；间距 0，由各自内边距分隔
        VBox right = new VBox(0);
        right.getStyleClass().add("panel-dark");
        chatScroll = new ScrollPane();
        chatScroll.getStyleClass().add("chat-content");
        chatScroll.setFitToWidth(true);
        chatScroll.setFitToHeight(true); // 消息区铺满正文窗口：内容少时 ChatView 拉伸到视口高（背景 #121314 铺满）
        chatScroll.setPrefHeight(200); // 固定 pref：否则 prefHeight 随消息内容增长，挤压右侧 VBox 把页签行压扁（探针验证）
        chatScroll.setContent(placeholder); // 激活会话后换 ChatView
        setupAutoScroll();
        WheelScrollAccelerator.attach(chatScroll); // 滚轮加速：每格固定像素滚动（替换 JavaFX 8 默认慢速比例滚动）
        inputView = new InputView(manager, MinionApp.config());
        emptyWorkspaceView = new EmptyWorkspaceView(new Runnable() {
            @Override public void run() { onNewWorkspace(wsList); } // 与侧栏「＋」同一入口
        });
        // 运行状态指示器：正文列左缘底部 Dock（不随消息滚动、不占聊天布局），仅当前会话运行态可见
        runningIndicator = new RunningIndicator();
        StackPane chatHost = new StackPane(chatScroll);
        activityPane = new ActivityPane(manager);
        todoPane = new TodoProgressPane(manager);
        javafx.animation.Timeline activityClock = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.seconds(1), e -> {
                    if (activityPane != null) {
                        if (activityPane.isVisible()) activityPane.refresh();
                        else activityPane.syncAvailability();
                    }
                    if (todoPane != null) todoPane.refresh();
                }));
        activityClock.setCycleCount(javafx.animation.Animation.INDEFINITE);
        activityClock.play();
        // v3：运行指示器改底部 Dock —— 740px 正文列对齐、位于滚动层之外（不随聊天内容滚走）。
        jumpBottomButton = new Button("回到底部");
        jumpBottomButton.getStyleClass().add("jump-bottom");
        jumpBottomButton.setVisible(false);
        jumpBottomButton.setManaged(false);
        jumpBottomButton.setOnAction(e -> {
            policy.forceFollow();
            showJumpBottom(false);
            chatScroll.setVvalue(1.0);
        });
        HBox indicatorDock = new HBox(runningIndicator, jumpBottomButton);
        indicatorDock.setSpacing(8);
        indicatorDock.setAlignment(Pos.BOTTOM_LEFT);
        indicatorDock.setMinWidth(0);
        indicatorDock.setPrefWidth(740);
        indicatorDock.setMaxWidth(740);
        // 关键：HBox 默认可被 StackPane 纵向拉满，会变成覆盖整个正文列的事件拦截层（滚轮/点击全失效）。
        // 高度必须收紧到自身 pref（仅 40px 高），且无背景、pickOnBounds=false：空白处放行到滚动区/正文。
        indicatorDock.setMaxHeight(Region.USE_PREF_SIZE);
        indicatorDock.setPadding(new Insets(0, 24, 10, 24));
        indicatorDock.setPickOnBounds(false); // 空白区域不拦截滚轮/点击；指示器自身仍可点击复制错误详情
        StackPane.setAlignment(indicatorDock, Pos.BOTTOM_CENTER);
        chatHost.getChildren().add(indicatorDock);
        // JavaFX 8 无 StackPane.setFillWidth/Height（12+ 才有）：用 max 钳制防默认 fill 拉伸铺满
        runningIndicator.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        VBox.setVgrow(chatHost, Priority.ALWAYS); // 原 chatScroll 的 vgrow 约束移交 chatHost
        // 页签栏（右侧顶部，下带 1px 分隔线；页签为空时整行隐藏）
        tabs.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(tabs, Priority.ALWAYS);
        SVGPath folderIcon = IconFactory.folder();
        IconFactory.size(folderIcon, 13);
        tabsWorkspaceLabel = new Label();
        tabsWorkspaceLabel.getStyleClass().add("tabs-crumb-text");
        HBox tabsCrumb = new HBox(6, folderIcon, tabsWorkspaceLabel);
        tabsCrumb.setAlignment(Pos.CENTER_RIGHT);
        tabsCrumb.getStyleClass().add("tabs-crumb");
        activityButton = new Button("子代理活动");
        activityButton.getStyleClass().add("activity-toggle");
        activityButton.setOnAction(e -> toggleActivityPane());
        activityPane.setToggleButton(activityButton);
        tabsBar = new HBox(4, tabs, activityButton, tabsCrumb);
        tabsBar.getStyleClass().add("tabs-bar");
        updateWorkspaceCrumb();
        tabs.getTabs().addListener((ListChangeListener<Tab>) c -> {
            boolean empty = tabs.getTabs().isEmpty();
            tabsBar.setVisible(!empty);
            tabsBar.setManaged(!empty);
        });
        // 启动时无页签（懒加载）；注册监听后立即同步一次初始可见性
        tabsBar.setVisible(!tabs.getTabs().isEmpty());
        tabsBar.setManaged(!tabs.getTabs().isEmpty());
        // C-10：活动面板停靠在右侧整列（页签栏下方到窗口底部）；正文、任务进度条、输入框同属左侧聊天列。
        // 打开活动面板时只收窄聊天列，三者仍沿同一条内容列对齐，输入框/进度条不会落到活动面板下方。
        HBox.setHgrow(chatHost, Priority.ALWAYS);
        StackPane.setAlignment(chatHost, Pos.CENTER_LEFT);
        VBox chatColumn = new VBox(0, chatHost, todoPane, inputView);
        chatColumn.setMinWidth(0);
        HBox.setHgrow(chatColumn, Priority.ALWAYS);
        HBox contentRow = new HBox(chatColumn, activityPane);
        VBox.setVgrow(contentRow, Priority.ALWAYS);
        right.getChildren().setAll(tabsBar, contentRow);

        // 右侧面板外包 StackPane：ConfirmSheet 遮罩与卡片挂其顶层（遮罩范围即右侧，不越分隔线）
        StackPane rightStack = new StackPane(right);
        ConfirmSheet.setHost(rightStack);
        // 工具提问弹窗显示期间隐藏运行状态指示器（防"等待用户操作"被误判为卡死），关闭后恢复。
        // 与其它状态变化一样收敛到 syncIndicator：可见性口径由 SessionHandle/ConfirmSheet 单一真相推导，
        // 不再成对 suspend/resume（resume 与 setWaitingUser 共用可见性，两套入口会互相覆盖）
        ConfirmSheet.setVisibilityListener(showing -> Platform.runLater(() -> {
            syncIndicator(indicatorSession); // 遮挡态按指示器归属会话刷新（无归属时直接忽略）
        }));

        // 侧栏固定宽度（不随窗口百分比拉伸），右侧占满剩余宽度
        GridPane center = new GridPane();
        ColumnConstraints leftCol = new ColumnConstraints(SIDEBAR_WIDTH);
        leftCol.setMinWidth(SIDEBAR_WIDTH);
        leftCol.setPrefWidth(SIDEBAR_WIDTH);
        leftCol.setMaxWidth(SIDEBAR_WIDTH);
        ColumnConstraints rightCol = new ColumnConstraints();
        rightCol.setHgrow(Priority.ALWAYS);
        rightCol.setFillWidth(true);
        center.getColumnConstraints().addAll(leftCol, rightCol);
        RowConstraints row = new RowConstraints();
        row.setVgrow(Priority.ALWAYS); // 行撑满可用空间：chatScroll pref 固定后防底部留白
        center.getRowConstraints().add(row);
        center.add(sidebar, 0, 0);
        center.add(rightStack, 1, 0); // 右侧为 StackPane 宿主（ConfirmSheet 遮罩挂顶层，不越分隔线）
        root.setCenter(center);

        // 注册 manager 监听（Tab 维护；内容与 Task 5 一致，含 clearChatPane）
        manager.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) {
                Platform.runLater(() -> {
                    updateTab(h);
                    sessionList.refresh(); // 重命名后侧栏列表同步新标题（refresh 仅重建 cell，不触发回调，无通知循环）
                });
            }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                // P1-5：同一次 running 变化只投递**一个** FX 任务（页签 + 侧栏 + 输入区 + 指示器一起刷新）。
                // 旧实现页签与指示器各投递一次 runLater，输入区内部再套一次——同一状态被放大 3 倍。
                Platform.runLater(() -> {
                    updateTab(h);
                    if (sessionList != null) sessionList.updateStatus(h); // 侧栏圆点：运行绿 / 空闲无点
                    if (inputView != null) inputView.onRunningChanged(h, running);
                    // 仅指示器当前归属的会话反映到指示器；其它会话（含后台运行中的 A）只更新页签/输入区。
                    // syncIndicator 会按该句柄的 running/压缩/重试/停止/等待状态整体刷新（含运行结束复位）
                    if (indicatorOwns(indicatorSession, h)) syncIndicator(h);
                });
            }
            @Override public void onCompressingChanged(SessionHandle h, boolean compressing) {
                if (inputView != null) inputView.setCompressing(h, compressing);
                Platform.runLater(() -> {
                    // 仅指示器归属的会话；状态已存于 SessionHandle，切回该会话时由 syncIndicator 恢复
                    if (indicatorOwns(indicatorSession, h)) runningIndicator.setCompressing(compressing);
                });
            }
            @Override public void onRetryProgress(SessionHandle h, RetryProgress p) {
                Platform.runLater(() -> {
                    // 仅指示器归属的会话；进度已存于 SessionHandle，切回该会话时由 syncIndicator 恢复
                    if (indicatorOwns(indicatorSession, h)) runningIndicator.setRetryProgress(p);
                });
            }
            @Override public void onContextStatsChanged(SessionHandle h, int used, int max) {
                if (inputView != null) inputView.onContextStats(h, used, max);
            }
            @Override public void onSessionAskChanged(SessionHandle h, boolean asking, String question) {
                if (inputView != null) inputView.onAskChanged(h, asking, question);
                Platform.runLater(() -> {
                    // 提问挂起时 running 仍为 true：状态点必须切黄（页签 + 侧栏），
                    // 指示器则隐藏（保留运行态），回答完成/中断后恢复
                    updateTab(h);
                    if (sessionList != null) sessionList.updateStatus(h);
                    syncIndicator(h);
                });
            }
            @Override public void onSessionStopping(SessionHandle h) {
                Platform.runLater(() -> syncIndicator(h));
            }
            @Override public void onSessionActivated(SessionHandle h) {
                // 立即切指示器归属（本回调通常来自 FX 点击事件）：视图加载/历史重放可能排队几十毫秒，
                // 期间不能让上一会话的「正在加载中」继续显示在刚选中的空闲会话上
                bindIndicatorOnFx(h);
                hideActivityPane();
                Platform.runLater(() -> {
                    // 关键防环：连续快速切会话时，旧会话的 runLater 可能晚于新会话到达。
                    // 过期任务若继续 selectTab(旧h)，会触发 Tab 选中监听器把旧会话重新激活，两个过期任务交替
                    // 排队会把“旧→新→旧→新…”变成永久循环。只允许当前会话的任务更新视图和页签。
                    if (requiresAbortStaleActivation(manager.currentSession(), h)) return;
                    if (todoPane != null) todoPane.refresh();
                    // 跨工作空间切换会先经 onWorkspaceChanged→clearChatPane 清空指示器归属，
                    // 本激活任务排队在后；若当前选中仍是 h，重新绑定，避免 B 运行态被清掉后不再恢复
                    if (manager.currentSession() == h) bindIndicator(h);
                    if (!openedIds.contains(h.id)) {
                        openedIds.add(h.id); // 打开过的会话才有页签（懒加载）；无标题会话以「(新会话)」占位建页签，标题生成后 updateTab 刷新
                        addTab(h);
                    }
                    // 会话切换重新确定滚动归属；随后缓存视图/首次打开设置 vvalue 时会据此同步。
                    policy.forceFollow();
                    showJumpBottom(false);
                    selectTab(h);
                    if (chatView != null) chatView.rememberVvalue(chatScroll.getVvalue()); // 切走前记滚动位置
                    ChatView cached = viewCache.get(h.id);
                    if (cached != null) {
                        // 缓存命中：不重建消息区，只增量重放上次绑定后的新事件（毫秒级），恢复滚动位置
                        chatView = cached;
                        chatView.bind(true);
                        chatScroll.setContent(chatView);
                        chatScroll.setVvalue(chatView.savedVvalue());
                        if (inputView != null) inputView.bindSession(h);
                        sessionList.refresh(); // 激活即刷新该会话相对时间（不停留切换前旧值）
                        refreshSidebarHints(); // 输入区自动建会话（首个会话）后要让「暂无会话」提示消失
                        // 切会话：按新会话的完整状态刷新指示器（归属已在点击时切到 h；若期间又切走则 guard 忽略）
                        syncIndicator(h);
                        return;
                    }
                    chatView = ChatView.forSession(h);
                    viewCache.put(h.id, chatView);
                    chatView.setScrollBottomRequest(() -> {
                        policy.forceFollow();
                        // 双击 runLater 等本轮布局跑完再置底（layoutBounds 未布局时是旧值）。
                        // 若 vvalue 已是 1.0，setVvalue(1.0) 是 no-op（属性值不变不通知 skin，
                        // 内容变高后视口不会重新定位）——先落到 0.999999 再回 1.0，保证滚动动作真正执行。
                        Platform.runLater(() -> Platform.runLater(() -> {
                            if (chatScroll.getVvalue() >= 1.0) chatScroll.setVvalue(0.999999);
                            chatScroll.setVvalue(1.0);
                        }));
                    });
                    // 截断保活补偿：头部段被删 → 内容变矮，vvalue（归一化）不变时视口绝对位置下移。
                    // 双 runLater 等布局跑完再读高度（layoutBounds 是布局缓存，删除后未布局仍返回旧值）；
                    // 贴底（v=1）时公式自然收敛 1.0，无需分支。
                    chatView.setTrimListener(removedH -> Platform.runLater(() -> Platform.runLater(() -> {
                        Node content = chatScroll.getContent();
                        double viewport = chatScroll.getViewportBounds().getHeight();
                        double hNow = content != null ? content.getLayoutBounds().getHeight() : 0;
                        double hOld = hNow + removedH;              // 截断前内容高度
                        double scrollableOld = hOld - viewport;     // 截断前可滚动行程
                        double scrollableNew = hNow - viewport;     // 截断后可滚动行程
                        if (scrollableOld <= 0 || scrollableNew <= 0) return;
                        double v = chatScroll.getVvalue();
                        double v2 = v * scrollableOld / scrollableNew; // 视口顶部绝对位置守恒
                        chatScroll.setVvalue(Math.max(0.0, Math.min(1.0, v2)));
                    })));
                    chatView.bind(true);
                    chatScroll.setContent(chatView);
                    // 首次打开会话：等页签栏/输入区布局稳定后再贴底（历史长会话从最新消息看起）
                    final SessionHandle opened = h;
                    PauseTransition settle = new PauseTransition(Duration.millis(180));
                    settle.setOnFinished(ev -> {
                        if (chatView == null || chatView.handle() != opened) return;
                        if (chatScroll.getVvalue() >= 1.0) chatScroll.setVvalue(0.999999);
                        chatScroll.setVvalue(1.0);
                    });
                    settle.play();
                    if (inputView != null) inputView.bindSession(h);
                    sessionList.refresh(); // 激活即刷新该会话相对时间（不停留切换前旧值）
                    refreshSidebarHints(); // 输入区自动建会话（首个会话）后要让「暂无会话」提示消失
                    // 切会话：按新会话的完整状态刷新指示器（归属已在点击时切到 h；若期间又切走则 guard 忽略）
                    syncIndicator(h);
                });
            }
            @Override public void onWorkspaceChanged() {
                Platform.runLater(() -> {
                    clearChatPane();
                    // 切空间/改名会清空消息区；清掉页签选中防止旧页签仍高亮且无法再次点击激活。
                    if (tabs != null) tabs.getSelectionModel().clearSelection();
                    viewCache.clear(); // 工作空间切换：不跨空间残留缓存视图；openedIds 保留（页签与空间无关）
                    wsList.refresh();
                    sessionList.refresh();
                    updateWorkspaceCrumb();
                    applyWorkspaceAvailability(); // 工作空间增删：进入/退出空状态
                });
            }
            @Override public void onSessionDeleted(SessionHandle h) {
                Platform.runLater(() -> {
                    removeTabById(h.id);
                    openedIds.remove(h.id);
                    viewCache.remove(h.id); // 死页签清理（幂等：与 SessionListView.onDeleted 回调共存）
                    if (chatView != null && chatView.handle() == h) clearChatPane();
                    if (indicatorSession == h) resetIndicator(); // 指示器归属被删会话：复位（clearChatPane 已复位时幂等）
                    refreshSidebarHints();
                });
            }
            @Override public void onSessionsRestored() {
                // 后台恢复完成（可能来自后台线程）：侧栏列表从空填充为历史会话
                Platform.runLater(() -> {
                    restoringSessions = false;
                    if (sessionList != null) sessionList.refresh();
                    refreshSidebarHints();
                });
            }
            @Override public void onError(String message) {
                Platform.runLater(() -> {
                    if (restoringSessions) restoreErrorShown = true;
                    if (chatView != null) chatView.appendSystemLine(message);
                    System.err.println("[minion] " + message);
                });
            }
        });

        Scene scene = new Scene(frame);
        scene.getStylesheets().add(
                getClass().getResource("/theme/theme.css").toExternalForm());
        stage.setScene(scene);

        // 系统关闭事件（Alt+F4/任务栏关闭）与自绘 ✕ 共用 confirmClose
        stage.setOnCloseRequest(e -> {
            e.consume(); // 统一走 confirmClose（stage.close() 不触发 onCloseRequest，须自行 close）
            confirmClose();
        });

        ResizeHelper.attach(stage, frame); // 无边框窗口边缘/四角缩放

        // 先应用空状态再 show：Glass 的 setVisible(true) 与渲染线程并行，放在 show 之后首帧可能闪一下输入区
        restoringSessions = !manager.isRestoreCompleted();
        restoreErrorShown = false;
        applyWorkspaceAvailability(); // 首屏：无工作空间时直接进入空状态（不建默认空间）
        stage.show();
        // 首屏焦点显式给输入框（输入区可见时）：侧栏工具按钮已设不可聚焦，列表/页签等仍可能抢到首焦，
        // 统一落到输入框，进入软件即可直接打字；空状态（无工作空间）下输入区隐藏，不做处理
        Platform.runLater(() -> {
            if (inputView != null && inputView.isVisible()) inputView.focusInput();
        });

        // 历史会话后台恢复（P1，2026-10-31）：恢复成本随会话数线性增长（JSON + AgentLoop + 事件重放），
        // 不再压在首屏之前——窗口先可用，侧栏随后经 onSessionsRestored 填充。
        // 同步构造路径（单测/基准）已恢复过，这里幂等空转。
        manager.restoreAllSessionsAsync();
    }

    /** 顶部模型标签文本：显示当前模型的模型名（modelName），缺失时回退标识名（displayName） */
    private String modelLabelText() {
        ModelConfig c = manager.models().current();
        String name = (c != null && c.modelName != null && !c.modelName.trim().isEmpty())
                ? c.modelName.trim() : manager.models().currentName();
        return name;
    }

    /** 页签栏右侧的当前工作空间名（静态面包屑，切空间/改名时刷新；只展示，不可点） */
    private void updateWorkspaceCrumb() {
        if (tabsWorkspaceLabel == null) return;
        String name = manager.workspaces().currentName();
        tabsWorkspaceLabel.setText(name == null || name.trim().isEmpty() ? "未选择工作空间" : name);
    }

    /** 右上角 ⚙：打开设置窗，关闭后刷新顶部模型名（TitleBar.modelLabel() 持有引用） */
    private void openSettings() {
        SettingsDialog.show(stage, manager.models(), manager, MinionApp.config(),
                manager.mcpManager(), manager.plugins());
        if (titleBar != null) {
            titleBar.modelLabel().setText(modelLabelText());
        }
    }

    /**
     * 关闭确认（自绘 ✕ 按钮与 stage.setOnCloseRequest 共用）：
     * 无运行中会话直接退出；有则弹确认再退。stage.close() 不触发 onCloseRequest，须自行调用。
     * stage.close() 后补 Platform.exit()：即使有残留非模态窗口（如 JDK 版本警告），
     * 也强制 JavaFX 平台退出——否则 FX 线程不退，StatusDot 等 Timeline 动画持续刷新占 CPU。
     */
    private void confirmClose() {
        if (!manager.hasRunning()) {
            manager.shutdown();
            stage.close();
            Platform.exit();
            return;
        }
        Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                "仍有会话正在运行，确认退出？", ButtonType.OK, ButtonType.CANCEL);
        a.setHeaderText(null);                 // 去掉左边的"确认"文字（header 行移除 → 弹窗高度减一行）
        a.getDialogPane().setGraphic(null);    // 去掉叹号圆圈图标
        a.getDialogPane().getStyleClass().add("dialog-exit"); // 正文居中
        Theme.style(a);
        a.setTitle("退出确认");
        a.showAndWait();
        if (a.getResult() == ButtonType.OK) {
            manager.shutdown();
            stage.close();
            Platform.exit();
        }
    }

    /** 清空右侧面板：解绑事件流、回空白占位、解绑输入区（删除会话/切换工作空间后调用）。
     *  视图内容保留在缓存中（下次激活增量重放），不 clear 销毁——销毁由 viewCache 清理（删除/切空间）连带 GC。 */
    private void clearChatPane() {
        if (chatView != null) chatView.bind(false); // 分离监听器（EventList 缓冲保留，视图缓存保留）
        chatView = null;
        chatScroll.setContent(placeholder); // 无活动会话：空白占位
        if (inputView != null) inputView.bindSession(null); // current=null → 下次发送自动建会话
        resetIndicator(); // 无活动会话：指示器清空归属并复位隐藏
    }

    /** 指示器可见条件（纯静态可单测）：运行中且不在等待用户操作（提问挂起/确认卡片） */
    static boolean indicatorAllowed(boolean running, boolean askPending, boolean confirmShowing) {
        return running && !askPending && !confirmShowing;
    }

    /** 指示器归属判定（纯静态可单测）：只有当前绑定会话的事件才能改变指示器。
     *  后台运行中的其它会话（如 A）不参与，防「A 运行中，切到空闲 B 仍显示正在加载」 */
    static boolean indicatorOwns(SessionHandle bound, SessionHandle event) {
        return bound != null && bound == event;
    }

    /** 切换指示器归属（FX 线程）：先整体复位上一会话的 running/压缩/重试/停止/等待/遮挡状态
     *  （RunningIndicator.setRunning(false) 会清全部子状态并停动画），再按目标句柄状态渲染。
     *  这样两个会话交替运行时也不会串台（旧实现同 running=true 时 setRunning(true) 不重置重试态）。 */
    private void bindIndicator(SessionHandle h) {
        if (indicatorSession == h) {
            syncIndicator(h); // 重复点选同一会话：仍按最新句柄状态刷新
            return;
        }
        runningIndicator.setRunning(false); // 完整复位上一会话，防跨会话残留
        indicatorSession = h;
        if (h != null) syncIndicator(h);
    }

    /** 非 FX 线程的激活回调也安全：投递到 FX；已在 FX 则立即切换（点击后立刻隐藏上一会话加载态）。 */
    private void bindIndicatorOnFx(final SessionHandle h) {
        if (Platform.isFxApplicationThread()) bindIndicator(h);
        else Platform.runLater(() -> bindIndicator(h));
    }

    /** 复位为「无归属会话」：清空归属并整体隐藏（FX 线程） */
    private void resetIndicator() {
        indicatorSession = null;
        runningIndicator.setRunning(false);
    }

    /** 指示器单一刷新入口：只接受当前归属会话；running/ask/确认卡片/停止/压缩/重试任何变化都走这里。
     *  子状态全部从 SessionHandle 读取（会话级），因此切换会话不会把 A 的加载/重试文案带到 B。 */
    private void syncIndicator(SessionHandle h) {
        if (!indicatorOwns(indicatorSession, h)) return;
        boolean allowed = indicatorAllowed(h.running, h.askPending, ConfirmSheet.isShowing());
        runningIndicator.setRunning(h.running, h.runStartedAt);       // 先刷运行态（带上会话本轮起点：切回续计已用时，不归零）
        runningIndicator.setPausedByModal(ConfirmSheet.isShowing());  // 遮挡态由单一真相驱动（不依赖成对 suspend/resume）
        runningIndicator.setStopping(h.running && h.stopRequested);
        runningIndicator.setWaitingUser(h.running && !allowed);       // 再刷等待态（可覆盖可见性）
        if (h.running) {
            // 子状态也按会话恢复：压缩/重试事件在非激活期间只存句柄，切回时由本入口统一落地
            runningIndicator.setCompressing(h.compressing);
            RetryProgress p = h.retryProgress == null ? RetryProgress.none() : h.retryProgress;
            runningIndicator.setRetryProgress(p);
        }
    }

    /** 自动滚动节流：流式增长触发的 setVvalue(1.0) 合并为每 150ms 至多一次。
     *  背景：JavaFX 8 ScrollPaneSkin 硬编码视口缓存，每次滚动都全量重绘离屏纹理上传 GPU，
     *  聊天内容大（长会话）且 es2 管线在 4K/老驱动下时，高频滚动会堵死渲染队列导致界面假死。
     *  节流显著降低重绘频率；最后一次请求以 ≤150ms 延迟保证执行（pending 标志防丢尾）。 */
    private final PauseTransition scrollThrottle = new PauseTransition(Duration.millis(150));
    private boolean scrollPending = false;

    private void requestAutoScroll() {
        if (scrollPending) return;
        scrollPending = true;
        scrollThrottle.setOnFinished(e -> {
            scrollPending = false;
            if (policy.shouldFollow()) chatScroll.setVvalue(1.0); // 完成后再确认仍贴底
        });
        scrollThrottle.playFromStart();
    }

    /** 需求：消息区自动滚动——贴底时随新内容滚到底，离开底部即暂停，拖回底部恢复。
     *  vmax 恒 1.0 不可用（vvalue 为归一化比例），内容增长改监听内容节点高度变化；
     *  会话切换时内容节点被替换，须随 contentProperty 重挂监听 */
    private void setupAutoScroll() {
        // 视口缓存按管线分流（P0，2026-10-31）：
        // - es2/d3d：保持关闭。ScrollPaneSkin 默认 viewport.setCache(true) 是离屏纹理，
        //   长会话内容高时每次滚动/更新都全量重绘并上传大纹理，es2 管线会堵死渲染队列（历史假死根因）。
        // - sw 软件管线：开启。软件渲染没有纹理上传成本，关闭缓存反而让每次滚动/流式刷新都重绘
        //   整个视口；实测 2x 渲染倍率下滚动 75→229 帧、流式 69→145 帧（见 2026-10-31 设计文档）。
        chatScroll.skinProperty().addListener((obs, ov, nv) -> {
            if (nv == null) return;
            // 延到下一 FX 任务：此时 Prism 管线已完成初始化（首次渲染前 getPipeline() 可能为 null，
            // 只靠 prism.order 回退会把默认 "es2,sw" 误判成硬件管线，从而漏开软件管线的缓存）
            Platform.runLater(this::applyViewportCache);
        });
        javafx.beans.value.ChangeListener<javafx.geometry.Bounds> contentGrew = (obs, o, n) -> {
            if (n != null && n.getHeight() > 0) {
                // 内容增长后按新高度重算贴底：视口/内容行程都变了，判据必须跟着更新。
                // 只看 vvalue 距底是否落在新容差内 —— 单次增长超过旧容差时 vvalue 监听会先判成
                // 「离开底部」而永久停跟，这里用增长后的行程重算一次挽回（用户在容差外上滚，仍保持暂停）。
                policy.sync(chatScroll.getVvalue(), eps());
            }
            if (policy.shouldFollow()) requestAutoScroll();
        };
        chatScroll.vvalueProperty().addListener((obs, ov, nv) -> {
            if (policy.isUserPaused()) {
                if (nv.doubleValue() >= 0.999) policy.resumeFromUserAtBottom();
            } else policy.sync(nv.doubleValue(), eps());
            showJumpBottom(policy.isUserPaused());
        });
        // 用户向上滚即暂停追尾；用显式意图状态替代“两屏容差猜用户是否在底部”。
        chatScroll.addEventFilter(javafx.scene.input.ScrollEvent.SCROLL, e -> {
            if (e.getDeltaY() > 0 && chatScroll.getContent() != null
                    && chatScroll.getContent().getLayoutBounds().getHeight()
                    > chatScroll.getViewportBounds().getHeight()) {
                policy.pauseForUser();
                showJumpBottom(true);
            }
        });
        chatScroll.contentProperty().addListener((obs, ov, nv) -> {
            if (ov != null) ov.layoutBoundsProperty().removeListener(contentGrew);
            if (nv != null) nv.layoutBoundsProperty().addListener(contentGrew);
        });
    }

    private void showJumpBottom(boolean show) {
        if (jumpBottomButton == null) return;
        jumpBottomButton.setVisible(show);
        jumpBottomButton.setManaged(show);
    }

    /** 按实际渲染管线设置消息区视口缓存（见 setupAutoScroll 注释）；须在 skin/管线就绪后调用 */
    private void applyViewportCache() {
        Node viewport = chatScroll.lookup(".viewport");
        if (viewport == null) return;
        if (RenderPipeline.isSoftware()) {
            viewport.setCache(true);
            viewport.setCacheHint(CacheHint.SPEED);
        } else {
            viewport.setCache(false);
        }
    }

    /** 动态容差（归一化）：FOLLOW_SCREENS×视口高/可滚动行程；未超一屏返回 1.0（恒贴底） */
    private double eps() {
        double viewport = chatScroll.getViewportBounds().getHeight();
        double content = chatScroll.getContent() != null
                ? chatScroll.getContent().getLayoutBounds().getHeight() : 0;
        return followEps(viewport, content, FOLLOW_SCREENS);
    }

    /**
     * 贴底容差倍数（用户已确认：由 0.5 屏放宽到 2 屏）。
     * 容差是一个视口上下；0.5 屏时代，单次内容增长（长工具输出/长回复一次到位）超过
     * 「半个视口」的像素量时，vvalue 距底距离瞬间超出旧容差 → 被判成「用户主动上滚」而永久停跟。
     */
    static final double FOLLOW_SCREENS = 2.0;

    /** 纯函数（供单测）：归一化容差 = screens×视口高/可滚动行程；行程 ≤0（未超一屏）返回 1.0 */
    static double followEps(double viewport, double content, double screens) {
        double scrollable = content - viewport;
        return scrollable <= 0 ? 1.0 : screens * viewport / scrollable;
    }

    /** 无工作空间空状态判定（纯函数，供单测） */
    static boolean showWorkspaceEmptyState(List<WorkspaceConfig> workspaces) {
        return workspaces == null || workspaces.isEmpty();
    }

    /** 无工作空间时的界面态：唯一入口（启动、工作空间增删、切换后调用） */
    private void applyWorkspaceAvailability() {
        boolean none = showWorkspaceEmptyState(manager.workspaces().list());
        if (inputView != null) {
            inputView.setVisible(!none); // 整块隐藏（含占位），不占布局
            inputView.setManaged(!none);
        }
        if (newSessionBtn != null) {
            newSessionBtn.setDisable(none);
            // Tooltip 缓存复用（幂等要求）：本方法在每次工作空间增删后都会调用，
            // 每次 new Tooltip 会持续产生短命节点（同 applyTabHead 的 Tooltip 复用修法）
            if (tipNewSession == null) {
                tipNewSession = new Tooltip("新建会话");
                tipNeedWorkspace = new Tooltip("请先创建工作空间");
            }
            newSessionBtn.setTooltip(none ? tipNeedWorkspace : tipNewSession);
        }
        if (none) {
            if (chatView != null) { // 保险：无空间时不应存在激活会话
                chatView.bind(false);
                chatView = null;
            }
            chatScroll.setContent(emptyWorkspaceView);
        } else if (chatView == null) {
            chatScroll.setContent(placeholder); // 有空间但无会话：保持原空白占位
        }
        refreshSidebarHints();
    }

    /** 侧栏空提示：列表为空时显示（叠加在列表顶部，不改变列表高度规则） */
    private void refreshSidebarHints() {
        if (sessionEmptyHint != null) {
            boolean empty = manager.sessions().isEmpty();
            if (empty) {
                sessionEmptyHint.setText(restoringSessions ? "正在恢复会话…"
                        : (restoreErrorShown ? "部分会话恢复失败" : "暂无会话"));
            }
            sessionEmptyHint.setVisible(empty);
        }
        if (wsEmptyHint != null) wsEmptyHint.setVisible(manager.workspaces().list().isEmpty());
    }

    private void toggleActivityPane() {
        if (activityPane == null) return;
        activityPane.toggle();
    }

    private void hideActivityPane() {
        if (activityPane != null) {
            activityPane.hide();
            activityPane.syncAvailability();
        }
    }

    private void onNewSession() {
        SessionHandle h = manager.createSession(null); // titlePending，无页签
        if (h == null) return; // 终审修复：当前空间删除中（后台 awaitTermination ≤5s）被点击，createSession 返回 null，忽略即可
        sessionList.refresh(); // createSession 无 Listener 通知，UI 层自行刷新
        refreshSidebarHints();
        manager.activateSession(h);
        // 会话激活后，onSessionActivated 回调在 show() 注册的监听器中绑定消息区与输入区
    }

    /** 新建工作空间弹窗（表单抽到 WorkspaceFormDialog：项目路径/主说明文件/技能路径 + 名称预校验） */
    private void onNewWorkspace(WorkspaceListView listView) {
        java.util.List<String> existing = new java.util.ArrayList<String>();
        for (WorkspaceConfig w : manager.workspaces().list()) existing.add(w.workSpaceName);
        WorkspaceFormDialog d = new WorkspaceFormDialog("新建工作空间",
                "新建工作空间", null, existing);
        Optional<WorkspaceConfig> r = d.showAndWait();
        if (!r.isPresent()) return;
        WorkspaceConfig v = r.get();
        if (!manager.addWorkspace(v.workSpaceName, v.workDir, v.projectMd, v.projectSkillsDir)) {
            Alert a = new Alert(Alert.AlertType.ERROR,
                    "名称非法或已存在；或路径不合法：项目路径须为已存在文件夹、"
                            + "主说明文件须为已存在文件、技能路径须为已存在文件夹"
                            + "（后两项留空视为合法）", ButtonType.OK);
            Theme.style(a);
            a.setTitle("新建失败");
            a.showAndWait();
        }
        listView.refresh();
        applyWorkspaceAvailability();                 // 首个空间：退出空状态（notifyWorkspaceChanged 已做一次，此处兜底）
        if (inputView.isVisible()) inputView.focusInput();
    }

    private static final int TAB_TITLE_MAX = 16; // 页签标题截取长度（过长撑宽页签栏致标题栏错乱）

    /** 页签标题：超 16 字符截断加省略号（完整标题挂 Tooltip，信息不丢失） */
    static String tabTitle(String title) {
        if (title != null && title.length() > TAB_TITLE_MAX) {
            return title.substring(0, TAB_TITLE_MAX) + "…";
        }
        return title;
    }

    /** 页签右键菜单文案：关闭其他（保留右键的页签） */
    static final String TAB_MENU_CLOSE_OTHERS = "关闭其他";
    /** 页签右键菜单文案：关闭所有（清空页签栏） */
    static final String TAB_MENU_CLOSE_ALL = "关闭所有";

    /** 「关闭其他」是否可用：至少两个页签才有其他可关（纯逻辑，单测） */
    static boolean canCloseOtherTabs(int openTabCount) {
        return openTabCount > 1;
    }

    /** 「关闭其他」要关闭的页签（纯逻辑，按引用比对页签对象）：保留 keep、其余按原顺序返回；
     *  keep 不在当前列表（已经被关闭/删除）或入参为 null 时返回空列表，避免误关全部 */
    static <T> List<T> tabsForCloseOthers(List<T> openTabs, T keep) {
        List<T> closing = new ArrayList<T>();
        if (openTabs == null || keep == null) return closing;
        boolean present = false;
        for (T t : openTabs) {
            if (t == keep) { present = true; break; }
        }
        if (!present) return closing;
        for (T t : openTabs) {
            if (t != keep) closing.add(t);
        }
        return closing;
    }

    /** 批量关闭确认文案（纯逻辑，单测）：无运行中返回 null 免确认；单个沿用单页签关闭文案；多个给出数量 */
    static String closeTabsConfirmMessage(List<String> runningTitles) {
        if (runningTitles == null || runningTitles.isEmpty()) return null;
        if (runningTitles.size() == 1) {
            String title = runningTitles.get(0);
            return "会话「" + (title == null ? "(新会话)" : title) + "」正在运行，关闭将中断运行，确认关闭？";
        }
        return "有 " + runningTitles.size() + " 个会话正在运行，关闭将中断运行，确认关闭？";
    }

    /** 构建页签右键菜单（单测）：关闭其他 / 关闭所有；每次弹出前按当前页签数刷新「关闭其他」禁用态 */
    static ContextMenu buildTabContextMenu(final Runnable closeOthers, final Runnable closeAll,
                                           final IntSupplier openTabCount) {
        final ContextMenu menu = new ContextMenu();
        final MenuItem closeOthersItem = new MenuItem(TAB_MENU_CLOSE_OTHERS);
        final MenuItem closeAllItem = new MenuItem(TAB_MENU_CLOSE_ALL);
        closeOthersItem.setOnAction(e -> closeOthers.run());
        closeAllItem.setOnAction(e -> closeAll.run());
        closeOthersItem.setDisable(!canCloseOtherTabs(openTabCount.getAsInt()));
        menu.getItems().addAll(closeOthersItem, closeAllItem);
        menu.setOnShowing(e -> closeOthersItem.setDisable(!canCloseOtherTabs(openTabCount.getAsInt())));
        return menu;
    }

    private void updateTab(SessionHandle h) {
        for (Tab t : tabs.getTabs()) {
            if (h.id.equals(t.getUserData())) {
                applyTabHead(t, h);
                return;
            }
        }
        if (openedIds.contains(h.id)) addTab(h); // 补建页签（无标题会话标题生成后；已关闭页签的不复活——openedIds 已移除）
    }

    private void addTab(SessionHandle h) {
        Tab t = new Tab();
        t.setUserData(h.id);
        t.setClosable(true);
        applyTabHead(t, h); // 首次建头部：状态点/Tooltip 各建一次，之后只更新
        t.setOnCloseRequest(e -> {
            e.consume(); // 不触发 TabPane 默认移除，由本流程显式移除
            requestCloseTab(t);
        });
        // 页签右键菜单：关闭其他（保留本页签）/ 关闭所有；由 TabHeaderSkin 在右键页签头时自动弹出
        t.setContextMenu(buildTabContextMenu(() -> closeOtherTabs(t), this::closeAllTabs,
                tabs.getTabs()::size));
        tabs.getTabs().add(t);
        tabs.getSelectionModel().select(t);
    }

    /** 页签对应的会话句柄（跨工作空间查找）；已删除的孤儿页签返回 null */
    private SessionHandle sessionOf(Tab t) {
        Object id = t.getUserData();
        return id instanceof String ? manager.findSession((String) id) : null;
    }

    /** 批量关闭前确认：目标页签中无运行中会话直接放行；有则弹一次深色确认（取消/关闭弹窗 → false） */
    private boolean confirmCloseTabs(List<Tab> closing) {
        List<String> runningTitles = new ArrayList<String>();
        for (Tab t : closing) {
            SessionHandle h = sessionOf(t);
            if (h != null && h.running) runningTitles.add(h.title);
        }
        String message = closeTabsConfirmMessage(runningTitles);
        if (message == null) return true;
        Alert a = new Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL);
        a.setHeaderText(null);                 // 去掉左边的"确认"文字
        a.getDialogPane().setGraphic(null);    // 去掉叹号圆圈图标
        a.getDialogPane().getStyleClass().add("dialog-exit"); // 正文居中
        Theme.style(a);
        a.setTitle("关闭会话");
        a.showAndWait();
        return a.getResult() == ButtonType.OK;
    }

    /** 中断本次要关闭页签中仍在运行的会话（会话不删除，保留在左侧列表） */
    private void stopRunningTabs(List<Tab> closing) {
        for (Tab t : closing) {
            SessionHandle h = sessionOf(t);
            if (h != null && h.running) manager.stop(h);
        }
    }

    /** 页签 × 关闭（单个）：运行中先确认再中断；随后与批量关闭共用收尾 */
    private void requestCloseTab(Tab t) {
        if (!tabs.getTabs().contains(t)) return;
        List<Tab> closing = new ArrayList<Tab>();
        closing.add(t);
        if (!confirmCloseTabs(closing)) return;
        stopRunningTabs(closing);
        closeTabs(closing);
    }

    /** 右键「关闭其他」：保留 keep 页签并让它成为当前，其余页签走批量关闭 */
    private void closeOtherTabs(Tab keep) {
        if (!tabs.getTabs().contains(keep)) return; // 页签已被删除/关闭：不误关其他
        List<Tab> closing = tabsForCloseOthers(new ArrayList<Tab>(tabs.getTabs()), keep);
        if (closing.isEmpty()) return;
        if (!confirmCloseTabs(closing)) return;
        stopRunningTabs(closing);
        // 保留页签不是当前页签：先选中它（走既有切换/跨空间激活监听），再批量移除其余页签。
        // 这样 TabPane 在移除选中项时不会自动挑选即将被关闭的邻页签，关闭后当前会话即 keep。
        if (tabs.getSelectionModel().getSelectedItem() != keep) {
            tabs.getSelectionModel().select(keep);
        }
        closeTabs(closing);
    }

    /** 右键「关闭所有」：确认一次后中断受影响运行中会话并清空页签栏 */
    private void closeAllTabs() {
        List<Tab> closing = new ArrayList<Tab>(tabs.getTabs());
        if (closing.isEmpty()) return;
        if (!confirmCloseTabs(closing)) return;
        stopRunningTabs(closing);
        closeTabs(closing);
    }

    /**
     * 批量关闭收尾（单页签 × 也复用）：先摘 openedIds / 视图缓存 / 状态点动画，再一次性 removeAll。
     * 一次性移除确保 TabPane 只看到最终页签集合（关闭所有→空，不会自动选中邻页签；关闭其他→保留页签已选中），
     * 防止逐个移除时自动选中邻页签 → onSessionActivated 把已关页签重新加回 openedIds 而复活。
     * 只有本次关闭包含当前正显示的会话时才解绑 currentSession、清空消息区/输入区/指示器。
     */
    private void closeTabs(List<Tab> closing) {
        if (closing == null || closing.isEmpty()) return;
        List<Tab> present = new ArrayList<Tab>();
        for (Tab t : closing) {
            if (tabs.getTabs().contains(t)) present.add(t);
        }
        if (present.isEmpty()) return;
        String shownId = chatView == null || chatView.handle() == null ? null : chatView.handle().id;
        boolean shownClosed = false;
        List<SessionHandle> handles = new ArrayList<SessionHandle>();
        for (Tab t : present) {
            Object idObj = t.getUserData();
            if (idObj instanceof String) {
                String id = (String) idObj;
                openedIds.remove(id);
                viewCache.remove(id); // 解绑事件流并淘汰视图；已关闭页签的后续状态通知不再复活页签
                if (id.equals(shownId)) shownClosed = true;
                SessionHandle h = manager.findSession(id);
                if (h != null) handles.add(h);
            }
            stopTabPulse(t);
        }
        tabs.getTabs().removeAll(present); // 关键：一次性移除，避免逐个移除触发邻页签自动激活
        for (SessionHandle h : handles) {
            manager.deactivateSession(h); // 幂等：仅 currentSession 命中才清（关闭其他时当前已是保留页签 → no-op）
        }
        if (shownClosed) {
            clearChatPane(); // 解绑并回空白占位、输入区 bindSession(null)、指示器复位
        }
    }

    /** 按会话 id 移除页签（删除联动；侧栏删除按钮回调与页签关闭共用） */
    private void removeTabById(String id) {
        for (Tab t : tabs.getTabs()) {
            if (id.equals(t.getUserData())) {
                stopTabPulse(t);
                tabs.getTabs().remove(t);
                return;
            }
        }
    }

    private void selectTab(SessionHandle h) {
        for (Tab t : tabs.getTabs()) {
            if (h.id.equals(t.getUserData())) {
                tabs.getSelectionModel().select(t);
                return;
            }
        }
    }

    /** 连续切会话的过期 runLater 识别（纯逻辑供回归测试）：当前会话已不是该任务对应的会话则必须放弃。 */
    static boolean requiresAbortStaleActivation(SessionHandle current, SessionHandle scheduled) {
        return current != scheduled;
    }

    /** 页签头部节点缓存键（Tab.getProperties）：状态点与 Tooltip 每个页签只建一次（P1-8）。
     *  旧实现每次 updateTab 都 new Circle + new Tooltip：旧 Circle 上的 INDEFINITE Timeline
     *  从不 stopPulseIn（StatusDot 类注释已写明必须回收），每回合泄漏 1~2 个无限动画。 */
    private static final String TAB_DOT_KEY = "minion.tabDot";
    private static final String TAB_TIP_KEY = "minion.tabTip";

    /** 刷新页签头部（标题/提示/状态点）：全部复用已建节点，running 变化只切换呼吸动画 */
    private void applyTabHead(Tab t, SessionHandle h) {
        String title = h.title == null ? "(新会话)" : h.title;
        t.setText(tabTitle(title));
        Object cachedTip = t.getProperties().get(TAB_TIP_KEY);
        Tooltip tip;
        if (cachedTip instanceof Tooltip) {
            tip = (Tooltip) cachedTip;
        } else {
            tip = new Tooltip();
            t.getProperties().put(TAB_TIP_KEY, tip);
            t.setTooltip(tip);
        }
        tip.setText(title); // 完整标题提示
        Object cachedDot = t.getProperties().get(TAB_DOT_KEY);
        Node dot;
        if (cachedDot instanceof Node) {
            dot = (Node) cachedDot;
        } else {
            dot = StatusDot.create(h.running, h.askPending, h.failed, h.unreadDone);
            t.getProperties().put(TAB_DOT_KEY, dot);
            t.setGraphic(dot);
        }
        StatusDot.update(dot, h.running, h.askPending, h.failed, h.unreadDone);
    }

    /** 页签回收：停止状态点呼吸动画（Timeline 强引用节点，节点离开场景图前必须停） */
    private void stopTabPulse(Tab t) {
        Object dot = t.getProperties().get(TAB_DOT_KEY);
        if (dot instanceof Node) StatusDot.stopPulseIn((Node) dot);
    }
}
