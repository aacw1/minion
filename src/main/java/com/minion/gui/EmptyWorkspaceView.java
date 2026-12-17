package com.minion.gui;

import com.minion.gui.icon.IconFactory;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.CornerRadii;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.RadialGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.SVGPath;

/**
 * 无工作空间时的正文引导（v3 界面优化）：480px 居中卡片 —— eyebrow + 标题 + 说明 + 三条要点 + 主按钮 + 约束脚注。
 * 仅 workspaces 为空时由 MainWindow 挂到消息区；样式全部在 theme.css（.ws-empty*）。
 * 文案改动必须先改设计文档与 {@link EmptyWorkspaceView} 常量，并有单测兜底。
 */
public class EmptyWorkspaceView extends StackPane {

    public static final String EYEBROW = "开始使用";
    public static final String TITLE = "还没有工作空间";
    public static final String LEAD = "工作空间是 minion 的文件边界 —— 读取、写入和所有输出都发生在它指向的项目目录里。";
    public static final String POINT_DIRECTORY = "选择一个已存在的项目文件夹作为工作空间";
    public static final String POINT_OPTIONAL = "可填项目主说明文件与技能目录（可选）";
    public static final String POINT_CURRENT = "首个工作空间自动成为当前工作空间";
    public static final String BUTTON_CREATE = "新建工作空间";
    public static final String NOTE = "所有文件读写都限制在工作空间目录内";

    public EmptyWorkspaceView(Runnable onCreate) {
        // 被 chatScroll(fitToWidth/fitToHeight) 拉伸到视口大小，内部卡片按 pref 尺寸居中
        setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        VBox card = new VBox();
        card.getStyleClass().add("ws-empty-card");
        card.setAlignment(Pos.TOP_LEFT);
        card.setPrefWidth(480);
        card.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        Label eyebrow = new Label(EYEBROW);
        eyebrow.getStyleClass().add("ws-empty-eyebrow");

        Label title = new Label(TITLE);
        title.getStyleClass().add("ws-empty-title");
        VBox.setMargin(title, new Insets(8, 0, 0, 0));

        Label lead = new Label(LEAD);
        lead.getStyleClass().add("ws-empty-lead");
        lead.setWrapText(true);
        lead.setMaxWidth(420);
        VBox.setMargin(lead, new Insets(10, 0, 0, 0));

        VBox points = new VBox(12);
        points.getStyleClass().add("ws-empty-points");
        points.getChildren().addAll(point(POINT_DIRECTORY), point(POINT_OPTIONAL), point(POINT_CURRENT));
        VBox.setMargin(points, new Insets(22, 0, 0, 0));

        SVGPath plus = IconFactory.plus();
        IconFactory.size(plus, 14);
        Button create = new Button(BUTTON_CREATE, plus);
        create.getStyleClass().add("ws-empty-btn");
        create.setOnAction(e -> onCreate.run());
        VBox.setMargin(create, new Insets(26, 0, 0, 0));

        Label note = new Label(NOTE);
        note.getStyleClass().add("ws-empty-note");
        VBox.setMargin(note, new Insets(14, 0, 0, 0));

        card.getChildren().addAll(eyebrow, title, lead, points, create, note);
        getChildren().addAll(glow(), card);
    }

    /** 轻微珊瑚光晕：静态 RadialGradient，无动画/无 effect（低端机性能红线，见 theme.css 输入框注释） */
    private static Region glow() {
        Region glow = new Region();
        glow.setMouseTransparent(true);
        glow.setPrefSize(680, 500);
        glow.setMaxSize(680, 500);
        glow.setBackground(new Background(new BackgroundFill(
                new RadialGradient(0, 0, 0.5, 0.5, 0.62, true, CycleMethod.NO_CYCLE,
                        new Stop(0, Color.web("#FF8A65", 0.075)),
                        new Stop(0.55, Color.web("#FF8A65", 0.022)),
                        new Stop(0.72, Color.TRANSPARENT)),
                CornerRadii.EMPTY, Insets.EMPTY)));
        return glow;
    }

    /** 一条要点：珊瑚方块内勾 + 文案（左对齐） */
    private static HBox point(String text) {
        Region box = new Region();
        box.getStyleClass().add("dot");
        box.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        SVGPath check = IconFactory.check();
        IconFactory.size(check, 10);
        StackPane icon = new StackPane(box, check);
        icon.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        Label label = new Label(text);
        label.getStyleClass().add("txt");

        HBox row = new HBox(10);
        row.setAlignment(Pos.TOP_LEFT);
        row.getStyleClass().add("ws-empty-point");
        row.getChildren().addAll(icon, label);
        return row;
    }
}
