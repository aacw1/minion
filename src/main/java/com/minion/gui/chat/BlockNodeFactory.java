package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;
import com.minion.gui.chat.MarkdownRenderer.Span;
import com.minion.gui.chat.MarkdownRenderer.TableRowData;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/**
 * Markdown 块结构 → JavaFX 节点（最终回答用的富文本视图，样式类见 theme.css 的 md-*）。
 *
 * 只负责构建节点、不处理复制/切换；复制与纯文本视图由 {@link MarkdownAnswerView} 承担。
 * 块内文字颜色用 setFill 显式设置（Text 节点响应 -fx-fill，-fx-text-fill 只对 Label 生效）。
 */
public class BlockNodeFactory {

    /** 正文/列表文字颜色 */
    private static final String TEXT_FILL = "#C9D4E3";
    /** 行内代码颜色 */
    private static final String CODE_FILL = "#79C0FF";

    public static javafx.scene.Node create(Block b) {
        switch (b.type) {
            case HEADING: {
                Label l = new Label(b.text == null ? "" : b.text);
                l.setWrapText(true);
                l.setMaxWidth(Double.MAX_VALUE);
                l.getStyleClass().addAll("md-block", "md-heading", "md-h" + headingLevel(b.level));
                return l;
            }
            case CODE: {
                Label l = new Label(b.text == null ? "" : b.text);
                l.setWrapText(true);
                l.setMaxWidth(Double.MAX_VALUE);
                l.getStyleClass().addAll("md-block", "code-block", "md-code-block");
                return l;
            }
            case PARAGRAPH: {
                TextFlow flow = paragraphFlow(b.text, b.spans);
                flow.getStyleClass().addAll("md-block", "md-paragraph");
                return flow;
            }
            case LIST: {
                VBox box = new VBox();
                box.getStyleClass().addAll("md-block", "md-list");
                for (Block item : b.items) {
                    HBox row = new HBox();
                    row.getStyleClass().add("md-list-row");
                    Label marker = new Label(item.listMarker == null || item.listMarker.isEmpty()
                            ? "•" : item.listMarker);
                    marker.getStyleClass().add("md-list-marker");
                    marker.setMinWidth(Region.USE_PREF_SIZE);
                    TextFlow flow = paragraphFlow(item.text, item.spans);
                    flow.getStyleClass().add("md-paragraph");
                    HBox.setHgrow(flow, Priority.ALWAYS);
                    row.getChildren().addAll(marker, flow);
                    box.getChildren().add(row);
                }
                return box;
            }
            case QUOTE: {
                Label l = new Label(b.text == null ? "" : b.text);
                l.setWrapText(true);
                l.setMaxWidth(Double.MAX_VALUE);
                l.getStyleClass().addAll("md-block", "md-quote");
                return l;
            }
            case TABLE: {
                GridPane grid = new GridPane();
                grid.getStyleClass().addAll("md-block", "md-table");
                int rowIdx = 0;
                for (TableRowData r : b.rows) {
                    for (int c = 0; c < r.cells.size(); c++) {
                        Label cell = new Label(r.cells.get(c));
                        cell.getStyleClass().add("md-table-cell");
                        if (r.header) cell.getStyleClass().add("md-table-head");
                        cell.setWrapText(true);
                        grid.add(cell, c, rowIdx);
                    }
                    rowIdx++;
                }
                return grid;
            }
            case RULE: {
                Region line = new Region();
                line.getStyleClass().addAll("md-block", "md-rule");
                line.setMinHeight(1);
                line.setPrefHeight(1);
                line.setMaxWidth(Double.MAX_VALUE);
                return line;
            }
            default:
                return new Label(b.text == null ? "" : b.text);
        }
    }

    /** 段落 / 列表项类块共用的 TextFlow（span 样式继承、行距与可换行宽度约束一致） */
    private static TextFlow paragraphFlow(String fallbackText, java.util.List<Span> spans) {
        TextFlow flow = new TextFlow();
        flow.setLineSpacing(3);
        flow.setMaxWidth(Double.MAX_VALUE);
        if (spans == null || spans.isEmpty()) {
            flow.getChildren().add(plainText(fallbackText));
        } else {
            for (Span s : spans) flow.getChildren().add(spanText(s));
        }
        return flow;
    }

    private static Text plainText(String text) {
        Text t = new Text(text == null ? "" : text);
        t.setFill(Color.web(TEXT_FILL));
        return t;
    }

    private static Text spanText(Span s) {
        Text t = new Text(s.text == null ? "" : s.text);
        if (s.style != null) {
            if (s.style.contains("bold")) t.getStyleClass().add("md-inline-bold");
            if (s.style.contains("italic")) t.getStyleClass().add("md-inline-italic");
            if (s.style.contains("strike")) t.setStrikethrough(true);
            if (s.style.contains("code")) {
                t.getStyleClass().add("md-inline-code");
                t.setFill(Color.web(CODE_FILL));
            } else {
                t.setFill(Color.web(TEXT_FILL));
            }
        } else {
            t.setFill(Color.web(TEXT_FILL));
        }
        return t;
    }

    private static int headingLevel(int level) {
        if (level < 1) return 1;
        return Math.min(level, 6);
    }
}
