package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;
import com.minion.gui.chat.MarkdownRenderer.Span;
import com.minion.gui.chat.MarkdownRenderer.TableRowData;
import javafx.scene.control.Label;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/**
 * Markdown 块结构 → JavaFX 节点（最终回答用的富文本视图，样式类见 theme.css 的 md-*）。
 *
 * 只负责构建节点、不处理复制/切换；复制与纯文本视图由 {@link MarkdownAnswerView} 承担。
 * 块内文字颜色用 setFill 显式设置（Text 节点响应 -fx-fill，-fx-text-fill 只对 Label 生效）。
 */
public class BlockNodeFactory {

    /** 正文/列表文字颜色（与 md-answer 文字阶梯一致；2026-12-26 提亮） */
    private static final String TEXT_FILL = "#DFE7F2";
    /** 行内代码颜色：贴近正文色，不再用亮蓝抢占主文字注意力 */
    private static final String CODE_FILL = "#E2EAF5";
    /** 正文/列表 TextFlow 行间距：16px 雅黑自然行高约 20.3px + 6.5px ≈ 26.8px（约 1.68 倍） */
    private static final double BODY_LINE_SPACING = 6.5;
    /** 表格列的最小自然宽度上限：长内容表在总宽不足时，短列至少保留约 5 个中文字的宽度，
     *  不允许 GridPane 把「试验」「渲染路径」这类短列压成单字竖排（线上实证）。 */
    private static final double TABLE_MIN_COL_WIDTH = 72.0;
    /** 与 theme.css .md-table-cell 一致的表格字体（列自然宽度测量用） */
    private static final String TABLE_FONT_FAMILY = "微软雅黑";
    private static final double TABLE_FONT_SIZE = 15.0;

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
                grid.setMaxWidth(Double.MAX_VALUE);
                int cols = 0;
                for (TableRowData r : b.rows) cols = Math.max(cols, r.cells.size());
                double[] naturalWidths = new double[cols];
                int rowIdx = 0;
                for (TableRowData r : b.rows) {
                    for (int c = 0; c < r.cells.size(); c++) {
                        String text = r.cells.get(c);
                        Label cell = new Label(text);
                        cell.getStyleClass().add("md-table-cell");
                        if (r.header) cell.getStyleClass().add("md-table-head");
                        cell.setWrapText(true);
                        grid.add(cell, c, rowIdx);
                        naturalWidths[c] = Math.max(naturalWidths[c], measureTableText(text, r.header));
                    }
                    rowIdx++;
                }
                // 自然宽度给 pref；总宽不足时允许收缩，但短列的下限取 min(自然宽度, 72px)。
                // GridPane 默认会尊重 minWidth、按 pref 参与收缩；长文本列因此换行变高，
                // 而不是把短列压成一个字宽。剩余宽度由 hgrow 分配给各列。
                for (int c = 0; c < cols; c++) {
                    ColumnConstraints cc = new ColumnConstraints();
                    double natural = Math.max(naturalWidths[c], 1.0);
                    cc.setMinWidth(Math.min(natural, TABLE_MIN_COL_WIDTH));
                    cc.setPrefWidth(natural);
                    cc.setHgrow(Priority.ALWAYS);
                    grid.getColumnConstraints().add(cc);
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
        flow.setLineSpacing(BODY_LINE_SPACING);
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

    /** 表格单元格单行自然宽度（近似实际渲染，用于列宽分配；仅权重/下限使用，不要求像素级精确） */
    private static double measureTableText(String text, boolean header) {
        Text t = new Text(text == null ? "" : text);
        t.setFont(Font.font(TABLE_FONT_FAMILY,
                header ? FontWeight.BOLD : FontWeight.NORMAL, TABLE_FONT_SIZE));
        return Math.ceil(t.getLayoutBounds().getWidth()) + 4.0;
    }
}
