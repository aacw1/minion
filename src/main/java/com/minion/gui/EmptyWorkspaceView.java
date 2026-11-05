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
 * 无工作空间时的正文引导：标题 + 两条要点 + 新建按钮 + 路径约束小字。
 * 仅 workspaces 为空时由 MainWindow 挂到消息区；样式全部在 theme.css（.ws-empty*）。
 * 文案改动必须先改设计文档与 {@link #EmptyWorkspaceView} 常量，并有单测兜底。
 */
public class EmptyWorkspaceView extends StackPane {

    public static final String TITLE = "先创建一个工作空间";
    public static final String SUBTITLE = "工作空间决定了 minion 能在哪里读写文件";
    public static final String POINT_FILES = "需要读写的文件，需要放进工作空间目录";
    public static final String POINT_OUTPUT = "所有输出的文件也都会写在这个目录";
    public static final String BUTTON_CREATE = "新建工作空间";
    public static final String NOTE = "项目路径须为已存在的文件夹";

    public EmptyWorkspaceView(Runnable onCreate) {
        // 被 chatScroll(fitToWidth/fitToHeight) 拉伸到视口大小，内部 VBox 按 pref 尺寸居中
        setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        VBox card = new VBox();
        card.getStyleClass().add("ws-empty");
        card.setAlignment(Pos.CENTER);
        card.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        Label title = new Label(TITLE);
        title.getStyleClass().add("ws-empty-title");

        Label sub = new Label(SUBTITLE);
        sub.getStyleClass().add("ws-empty-sub");

        VBox points = new VBox();
        points.getStyleClass().add("ws-empty-points");
        points.getChildren().addAll(point(POINT_FILES), point(POINT_OUTPUT));

        SVGPath plus = IconFactory.plus();
        IconFactory.size(plus, 14);
        Button create = new Button(BUTTON_CREATE, plus);
        create.getStyleClass().add("ws-empty-btn");
        create.setOnAction(e -> onCreate.run());

        Label note = new Label(NOTE);
        note.getStyleClass().add("ws-empty-note");

        VBox.setMargin(create, new Insets(26, 0, 0, 0)); // 设计稿：主按钮距要点区 26px

        card.getChildren().addAll(title, sub, points, create, note);
        getChildren().addAll(glow(), card);
    }

    /** 轻微珊瑚光晕：静态 RadialGradient，无动画/无 effect（低端机性能红线，见 theme.css 输入框注释） */
    private static Region glow() {
        Region glow = new Region();
        glow.setMouseTransparent(true);
        glow.setPrefSize(680, 460);
        glow.setMaxSize(680, 460);
        glow.setBackground(new Background(new BackgroundFill(
                new RadialGradient(0, 0, 0.5, 0.5, 0.62, true, CycleMethod.NO_CYCLE,
                        new Stop(0, Color.web("#FF8A65", 0.075)),
                        new Stop(0.55, Color.web("#FF8A65", 0.022)),
                        new Stop(0.72, Color.TRANSPARENT)),
                CornerRadii.EMPTY, Insets.EMPTY)));
        return glow;
    }

    /** 一条要点：珊瑚方块内勾 + 文案（左对齐；两行文字起点一致） */
    private static HBox point(String text) {
        Region box = new Region();
        box.getStyleClass().add("dot");
        box.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        SVGPath check = IconFactory.check();
        IconFactory.size(check, 9);
        StackPane icon = new StackPane(box, check);
        icon.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        Label label = new Label(text);
        label.getStyleClass().add("txt");

        HBox row = new HBox();
        row.getStyleClass().add("ws-empty-point");
        row.getChildren().addAll(icon, label);
        return row;
    }
}
