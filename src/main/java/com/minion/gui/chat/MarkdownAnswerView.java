package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

import java.util.List;

/**
 * 最终回答的 Markdown 富文本视图：结构化块 + 「复制回答」 + 「纯文本」切换。
 *
 * - 只用于主代理轮末定稿的最终回答；流式期间与中间输出仍走原 MessageTextArea。
 * - 原始 Markdown 保存在本视图内，供「复制回答」使用；不依赖流式缓冲（下一轮清空后仍可复制）。
 * - 「纯文本」切回同一个只读 MessageTextArea（由 ChatView 在定稿时写入精确展平文本），
 *   原生拖选/双击/Ctrl+C/右键菜单因此保留；富文本视图中整条复制用「复制回答」。
 */
public class MarkdownAnswerView extends VBox {

    static final String COPY_TEXT = "复制回答";
    static final String COPIED_TEXT = "已复制 ✓";
    static final String PLAIN_TEXT = "纯文本";
    static final String FORMATTED_TEXT = "格式化";
    static final long COPY_FEEDBACK_MS = 1500L;

    /** H1–H3 作为分节标题，在 15px 基础块距之外再留出的上边距（非首块才加）。 */
    static final double SECTION_HEADING_EXTRA_TOP = 15.0;

    /** 最终回答的原始 Markdown（已清洗 U+FFFD；代码围栏等语法原样保留） */
    private final String markdown;
    /** 富文本块容器 */
    private final VBox richBox = new VBox();
    /** 与 ChatView.Seg 共用的纯文本只读区（切换显示时复用，不重建） */
    private final MessageTextArea plainArea;
    private final Label copyAction;
    private final Label toggleAction;
    private boolean showingPlain;
    private PauseTransition copyFeedback;

    public MarkdownAnswerView(String markdown, MessageTextArea plainArea) {
        this.markdown = ChatText.sanitize(markdown);
        this.plainArea = plainArea;
        getStyleClass().add("md-answer");
        setMaxWidth(Double.MAX_VALUE);

        richBox.getStyleClass().add("md-answer-rich");
        List<Block> blocks = MarkdownRenderer.parse(this.markdown);
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            Node node = BlockNodeFactory.create(b);
            // H1–H3 前额外留白（加上 VBox 的 15px 基础块距合计 30px）；首块不加，避免整条回答顶边发空。
            if (i > 0 && b.type == Block.Type.HEADING && b.level >= 1 && b.level <= 3) {
                VBox.setMargin(node, new Insets(SECTION_HEADING_EXTRA_TOP, 0, 0, 0));
            }
            richBox.getChildren().add(node);
        }

        // 默认显示富文本；原纯文本区先摘出布局（不参与高度计算），切换时才挂回
        plainArea.setVisible(false);
        plainArea.setManaged(false);
        plainArea.deselect();

        copyAction = actionLabel(COPY_TEXT, this::copyAnswer);
        toggleAction = actionLabel(PLAIN_TEXT, this::togglePlainView);

        HBox footer = new HBox();
        footer.getStyleClass().add("md-answer-actions");
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.getChildren().addAll(copyAction, toggleAction);

        getChildren().addAll(richBox, plainArea, footer);
    }

    /** 可点击的文字操作项：鼠标点击 + 键盘 Enter/Space（与现有折叠头部的键盘可达性一致） */
    private static Label actionLabel(String text, Runnable action) {
        Label label = new Label(text);
        label.getStyleClass().add("md-answer-action");
        label.setCursor(Cursor.HAND);
        label.setFocusTraversable(true);
        label.setMinWidth(Region.USE_PREF_SIZE);
        label.setOnMouseClicked(e -> {
            label.requestFocus();
            action.run();
        });
        label.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER || e.getCode() == KeyCode.SPACE) {
                e.consume();
                action.run();
            }
        });
        return label;
    }

    /** 复制原始 Markdown（不截断；代码围栏、表格语法等保留）。按钮短暂反馈「已复制 ✓」 */
    public void copyAnswer() {
        ClipboardContent cc = new ClipboardContent();
        cc.putString(markdown);
        Clipboard.getSystemClipboard().setContent(cc);
        if (copyFeedback != null) copyFeedback.stop();
        copyAction.setText(COPIED_TEXT);
        copyFeedback = new PauseTransition(Duration.millis(COPY_FEEDBACK_MS));
        copyFeedback.setOnFinished(e -> {
            copyFeedback = null;
            copyAction.setText(COPY_TEXT);
        });
        copyFeedback.play();
    }

    /** 切换富文本/纯文本视图（纯文本使用同一 MessageTextArea，保留原生选区） */
    public void togglePlainView() {
        setShowingPlain(!showingPlain);
    }

    public void setShowingPlain(boolean plain) {
        if (showingPlain == plain) return;
        showingPlain = plain;
        richBox.setVisible(!plain);
        richBox.setManaged(!plain);
        plainArea.setVisible(plain);
        plainArea.setManaged(plain);
        toggleAction.setText(plain ? FORMATTED_TEXT : PLAIN_TEXT);
        if (!plain) plainArea.deselect();
    }

    public boolean isShowingPlain() { return showingPlain; }

    /** 该视图对应的原始 Markdown（诊断/复制来源） */
    public String markdown() { return markdown; }

    /** 富文本块容器（诊断/探针用） */
    VBox richBox() { return richBox; }
}
