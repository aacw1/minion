package com.minion.gui.chat;

import com.minion.gui.theme.UiFonts;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 最终回答排版优化（2026-12-26，第一轮）：JFXPanel 真实组件 + theme.css 断言。
 *
 * 覆盖节奏（块距 / 行距 / 标题上边距 / 列表项间距 / 操作区上边距）、文字色、
 * 行内代码去亮蓝、表格 15px、引用 16px/2px 左线、操作区左对齐与 spacer 移除。
 */
public class MarkdownAnswerViewStyleTest {

    private static final String SAMPLE =
            "## 第一节\n\n"
            + "正文 `inline` 和 **加粗**。\n\n"
            + "### 第二节\n\n"
            + "#### 次要标题\n\n"
            + "> 引用文字\n\n"
            + "- 列表甲\n"
            + "- 列表乙\n\n"
            + "| 名称 | 值 |\n"
            + "|---|---|\n"
            + "| 甲 | 1 |\n\n"
            + "```java\n"
            + "int a = 1;\n"
            + "```\n";

    private static JFXPanel fxHost; // 强引用：防 JFXPanel 被回收导致 toolkit 退出

    @BeforeClass
    public static void initFx() throws Exception {
        if (fxHost == null) {
            final CountDownLatch latch = new CountDownLatch(1);
            javax.swing.SwingUtilities.invokeAndWait(new Runnable() {
                @Override public void run() {
                    fxHost = new JFXPanel(); // 构造即启动 JavaFX toolkit
                    latch.countDown();
                }
            });
            assertTrue("JavaFX toolkit 启动超时", latch.await(20, TimeUnit.SECONDS));
            Platform.setImplicitExit(false);
        }
    }

    private static <T> T onFx(Callable<T> body) throws Exception {
        final Object[] result = new Object[1];
        final Throwable[] error = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(new Runnable() {
            @Override public void run() {
                try {
                    result[0] = body.call();
                } catch (Throwable t) {
                    error[0] = t;
                } finally {
                    done.countDown();
                }
            }
        });
        assertTrue("FX 任务超时", done.await(20, TimeUnit.SECONDS));
        if (error[0] != null) throw new AssertionError(error[0]);
        @SuppressWarnings("unchecked") T out = (T) result[0];
        return out;
    }

    /** 放进有 theme.css 的合成场景里完成 CSS 与布局，返回已套样式的最终回答视图。 */
    private static MarkdownAnswerView styledView() {
        return styledView(SAMPLE);
    }

    private static MarkdownAnswerView styledView(String markdown) {
        MarkdownAnswerView view = new MarkdownAnswerView(markdown, new MessageTextArea(""));
        VBox root = new VBox(view);
        root.setStyle("-fx-background-color: #080C12;");
        root.setPrefWidth(740);
        Scene scene = new Scene(root, 740, 1400);
        scene.getStylesheets().add(MarkdownAnswerView.class.getResource("/theme/theme.css").toExternalForm());
        UiFonts.apply(root);
        root.applyCss();
        root.layout();
        root.applyCss();
        root.layout();
        return view;
    }

    private static List<Node> styleClass(Node root, String styleClass) {
        List<Node> out = new ArrayList<Node>();
        collect(root, styleClass, out);
        return out;
    }

    private static void collect(Node n, String styleClass, List<Node> out) {
        if (n.getStyleClass().contains(styleClass)) out.add(n);
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) collect(c, styleClass, out);
        }
    }

    private static HBox footerOf(MarkdownAnswerView view) {
        return (HBox) view.getChildrenUnmodifiable().get(2);
    }

    @Test
    public void verticalRhythm_matchesFirstRoundValues() throws Exception {
        onFx(() -> {
            MarkdownAnswerView view = styledView();
            VBox rich = view.richBox();
            assertEquals(15.0, rich.getSpacing(), 0.001);

            // 首块 H2 不加额外上边距；后续 H3 加 15px（+基础 15px 块距 = 上方 30px）；
            // H4–H6 本轮不额外加，沿用基础块距。
            List<Node> blocks = rich.getChildrenUnmodifiable();
            assertEquals(8, blocks.size());
            assertTrue(blocks.get(0).getStyleClass().contains("md-h2"));
            assertNull(VBox.getMargin(blocks.get(0)));
            assertTrue(blocks.get(2).getStyleClass().contains("md-h3"));
            Insets headingMargin = VBox.getMargin(blocks.get(2));
            assertEquals(MarkdownAnswerView.SECTION_HEADING_EXTRA_TOP, headingMargin.getTop(), 0.001);
            assertEquals(0.0, headingMargin.getRight(), 0.001);
            assertEquals(0.0, headingMargin.getBottom(), 0.001);
            assertEquals(0.0, headingMargin.getLeft(), 0.001);
            assertTrue(blocks.get(3).getStyleClass().contains("md-h4"));
            assertNull("H4 本轮不额外加上边距", VBox.getMargin(blocks.get(3)));

            // 段落/列表项的 TextFlow 行距（CSS 与 Java 分工：行距在工厂设置）
            TextFlow paragraph = (TextFlow) blocks.get(1);
            assertEquals(6.5, paragraph.getLineSpacing(), 0.001);
            VBox list = (VBox) blocks.get(5);
            assertEquals(6.0, list.getSpacing(), 0.001);
            TextFlow listItemFlow = (TextFlow) ((HBox) list.getChildrenUnmodifiable().get(0)).getChildrenUnmodifiable().get(1);
            assertEquals(6.5, listItemFlow.getLineSpacing(), 0.001);

            // 操作区：左对齐、无右侧 spacer、上方 16px 留白、操作项间距 14px
            HBox footer = footerOf(view);
            assertEquals(Pos.CENTER_LEFT, footer.getAlignment());
            assertEquals(2, footer.getChildrenUnmodifiable().size());
            assertEquals(16.0, footer.getPadding().getTop(), 0.001);
            assertEquals(0.0, footer.getPadding().getBottom(), 0.001);
            assertEquals(0.0, footer.getPadding().getLeft(), 0.001);
            assertEquals(14.0, footer.getSpacing(), 0.001);
            assertTrue(footer.getChildrenUnmodifiable().get(0) instanceof Label);
            assertTrue(footer.getChildrenUnmodifiable().get(1) instanceof Label);
            return null;
        });
    }

    @Test
    public void colorsAndTypography_formClearTextLadder() throws Exception {
        onFx(() -> {
            MarkdownAnswerView view = styledView();
            List<Node> blocks = view.richBox().getChildrenUnmodifiable();

            Label h2 = (Label) blocks.get(0);
            assertEquals(Color.web("#F3F6FA"), h2.getTextFill());
            Label h4 = (Label) blocks.get(3);
            assertEquals("H4 与标题同色", Color.web("#F3F6FA"), h4.getTextFill());

            TextFlow paragraph = (TextFlow) blocks.get(1);
            boolean sawBody = false;
            boolean sawInlineCode = false;
            for (Node n : paragraph.getChildrenUnmodifiable()) {
                Text t = (Text) n;
                if (t.getStyleClass().contains("md-inline-code")) {
                    sawInlineCode = true;
                    assertEquals("行内代码去掉亮蓝，贴近正文色", Color.web("#E2EAF5"), t.getFill());
                    assertEquals(14.0, t.getFont().getSize(), 0.01);
                } else if (t.getStyleClass().contains("md-inline-bold")) {
                    assertEquals(Color.web("#DFE7F2"), t.getFill());
                    sawBody = true;
                } else if (t.getText().contains("正文")) {
                    assertEquals(Color.web("#DFE7F2"), t.getFill());
                    sawBody = true;
                }
            }
            assertTrue("应有正文 span", sawBody);
            assertTrue("应渲染行内代码 span", sawInlineCode);

            Label quote = (Label) blocks.get(4);
            assertEquals(Color.web("#D6E0ED"), quote.getTextFill());
            assertEquals(16.0, quote.getFont().getSize(), 0.01);
            assertEquals(14.0, quote.getPadding().getLeft(), 0.01);
            assertEquals(1.0, quote.getPadding().getTop(), 0.01);
            assertEquals(2.0, quote.getBorder().getStrokes().get(0).getWidths().getLeft(), 0.01);

            GridPane table = (GridPane) blocks.get(6);
            List<Node> cells = styleClass(table, "md-table-cell");
            assertTrue(cells.size() >= 4);
            Label head = null;
            Label body = null;
            for (Node n : cells) {
                Label l = (Label) n;
                if (l.getStyleClass().contains("md-table-head")) head = l;
                else if (body == null) body = l;
                assertEquals("表格字号与列宽测量同源", 15.0, l.getFont().getSize(), 0.01);
            }
            assertTrue(head != null && body != null);
            assertEquals(Color.web("#F0F4FA"), head.getTextFill());
            assertEquals(Color.web("#D6E0ED"), body.getTextFill());

            Label codeBlock = (Label) blocks.get(7);
            assertEquals(Color.web("#DCE4EF"), codeBlock.getTextFill());
            return null;
        });
    }

    @Test
    public void markdownRendererInlineCodeStyleIsNotAffected() {
        // 纯解析层不动（样式表改动不应改变 span/列表 marker 等既有输出）
        List<MarkdownRenderer.Block> blocks = MarkdownRenderer.parse(SAMPLE);
        assertEquals(8, blocks.size());
        assertEquals("•", blocks.get(5).items.get(0).listMarker);
    }

    /** 表格字号 14→15 后，列宽测量同步 15px；长文本表仍不能让「试验」这类短列被压成单字竖排。 */
    @Test
    public void longTable_shortColumnsStayReadableAt15px() throws Exception {
        String md = "| 试验 | 命令 | 判读 |\n"
                + "|---|---|---|\n"
                + "| 命令解析 | `mvn -q compile` | 这是一段很长的说明文字，用来模拟实际表格里会换行的长内容，"
                + "检查表格列宽不足时短列不会被压成单字竖排，同时长列承担换行。再补一句让自然宽度明显超过正文列。 |\n";
        onFx(() -> {
            MarkdownAnswerView view = styledView(md);
            GridPane table = (GridPane) view.richBox().getChildrenUnmodifiable().get(0);
            List<Node> cells = styleClass(table, "md-table-cell");
            assertEquals(6, cells.size());
            Label first = (Label) cells.get(0);
            Label second = (Label) cells.get(1);
            Label bodyFirst = (Label) cells.get(3);
            Label bodySecond = (Label) cells.get(4);
            assertEquals("试验", first.getText());
            assertEquals("命令", second.getText());
            assertEquals("命令解析", bodyFirst.getText());
            assertTrue(bodySecond.getText().contains("mvn"));
            assertEquals(15.0, first.getFont().getSize(), 0.01);
            assertTrue("「试验」表头应保持单行，实际高度 " + first.getHeight(), first.getHeight() <= 30.0);
            assertTrue("「试验项目」短列应保留自然宽，实际 " + bodyFirst.getWidth(), bodyFirst.getWidth() >= 55.0);
            assertTrue("命令列不应被压成竖排，实际 " + bodySecond.getWidth(), bodySecond.getWidth() >= 55.0);
            return null;
        });
    }
}
