package com.minion.core.tools.docx;

import com.vladsch.flexmark.ast.AutoLink;
import com.vladsch.flexmark.ast.BlockQuote;
import com.vladsch.flexmark.ast.BulletList;
import com.vladsch.flexmark.ast.Code;
import com.vladsch.flexmark.ast.Emphasis;
import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ast.HardLineBreak;
import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.HtmlBlock;
import com.vladsch.flexmark.ast.HtmlCommentBlock;
import com.vladsch.flexmark.ast.HtmlEntity;
import com.vladsch.flexmark.ast.HtmlInline;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.ast.IndentedCodeBlock;
import com.vladsch.flexmark.ast.Link;
import com.vladsch.flexmark.ast.ListBlock;
import com.vladsch.flexmark.ast.ListItem;
import com.vladsch.flexmark.ast.OrderedList;
import com.vladsch.flexmark.ast.Paragraph;
import com.vladsch.flexmark.ast.SoftLineBreak;
import com.vladsch.flexmark.ast.StrongEmphasis;
import com.vladsch.flexmark.ast.Text;
import com.vladsch.flexmark.ast.ThematicBreak;
import com.vladsch.flexmark.ext.gfm.strikethrough.Strikethrough;
import com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension;
import com.vladsch.flexmark.ext.tables.TableBlock;
import com.vladsch.flexmark.ext.tables.TableBody;
import com.vladsch.flexmark.ext.tables.TableCell;
import com.vladsch.flexmark.ext.tables.TableHead;
import com.vladsch.flexmark.ext.tables.TableRow;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.ContentNode;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import com.vladsch.flexmark.util.misc.Extension;
import org.apache.poi.xwpf.usermodel.Borders;
import org.apache.poi.xwpf.usermodel.BreakType;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.UnderlinePatterns;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFNumbering;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTAbstractNum;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTInd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTLvl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrGeneral;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STNumberFormat;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STShd;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Markdown → XWPF 写入器（DocxWrite 新建正文、DocxEdit 追加正文共用）。
 * 支持标题/段落/粗斜体/删除线/行内代码/链接/图片占位/列表/表格/代码块/引用/分隔线/分页标记。
 * 仅依赖 flexmark AST 与 POI XWPF，不做 HTML 渲染。
 */
public final class DocxMarkdownWriter {

    /** 中文正文：宋体；西文：Times New Roman；标题：黑体/Arial；代码：Consolas */
    private static final String BODY_FONT = "宋体";
    private static final String BODY_LATIN = "Times New Roman";
    private static final String HEADING_FONT = "黑体";
    private static final String HEADING_LATIN = "Arial";
    private static final String CODE_FONT = "Consolas";

    private static final int[] HEADING_SIZE = {0, 22, 16, 14, 12, 12, 12};
    private static final int[] HEADING_BEFORE = {0, 240, 200, 160, 120, 100, 80};
    private static final int[] HEADING_AFTER = {0, 120, 100, 80, 60, 60, 60};

    private final XWPFDocument doc;
    private final DocxWriteOptions options;
    private final XWPFNumbering numbering;
    private int nextAbstractId;
    private BigInteger bulletAbstract;
    private BigInteger decimalAbstract;
    private int blocks;

    public DocxMarkdownWriter(XWPFDocument doc, DocxWriteOptions options) {
        this.doc = doc;
        this.options = options == null ? DocxWriteOptions.defaults() : options;
        XWPFNumbering existing = doc.getNumbering();
        this.numbering = existing == null ? doc.createNumbering() : existing;
        this.nextAbstractId = maxAbstractId(numbering);
    }

    /** 解析并追加 Markdown 到文档末尾 */
    public void render(String markdown) throws DocxException {
        String text = DocxSupport.sanitizeText(markdown);
        if (text.length() > DocxSupport.MAX_MARKDOWN_CHARS) {
            throw new DocxException("Markdown 内容过长（" + text.length() + " 字符，上限 "
                    + DocxSupport.MAX_MARKDOWN_CHARS + " 字符）");
        }
        if (text.trim().isEmpty()) return;

        MutableDataSet settings = new MutableDataSet();
        settings.set(Parser.EXTENSIONS, Arrays.<Extension>asList(
                TablesExtension.create(), StrikethroughExtension.create()));
        Document ast = Parser.builder(settings).build().parse(text);
        for (Node n = ast.getFirstChild(); n != null; n = n.getNext()) {
            renderBlock(n, 0);
        }
    }

    private void renderBlock(Node n, int depth) throws DocxException {
        if (n instanceof Heading) {
            bumpBlock();
            renderHeading((Heading) n);
        } else if (n instanceof Paragraph) {
            bumpBlock();
            renderParagraph((Paragraph) n, depth, false);
        } else if (n instanceof BulletList || n instanceof OrderedList) {
            bumpBlock();
            renderList((ListBlock) n, depth);
        } else if (n instanceof FencedCodeBlock || n instanceof IndentedCodeBlock) {
            bumpBlock();
            renderCodeBlock(n, depth);
        } else if (n instanceof BlockQuote) {
            bumpBlock();
            renderBlockQuote((BlockQuote) n, depth);
        } else if (n instanceof ThematicBreak) {
            bumpBlock();
            renderThematicBreak(depth);
        } else if (n instanceof TableBlock) {
            bumpBlock();
            renderTable((TableBlock) n);
        } else if (n instanceof HtmlBlock || n instanceof HtmlCommentBlock) {
            String raw = n.getChars() == null ? "" : n.getChars().toString().toLowerCase();
            if (raw.contains("pagebreak")) {
                bumpBlock();
                XWPFParagraph p = doc.createParagraph();
                p.createRun().addBreak(BreakType.PAGE);
            }
        } else {
            // 未知块：有子节点则继续，有纯文本则按段落输出（优雅降级）
            if (n.getFirstChild() != null) {
                for (Node c = n.getFirstChild(); c != null; c = c.getNext()) renderBlock(c, depth);
            } else if (n.getChars() != null && !n.getChars().toString().trim().isEmpty()) {
                bumpBlock();
                XWPFParagraph p = bodyParagraph(depth, false);
                addText(p, bodyStyle(), n.getChars().toString());
            }
        }
    }

    private void bumpBlock() throws DocxException {
        blocks++;
        if (blocks > DocxSupport.MAX_BLOCKS) {
            throw new DocxException("文档块数超过上限 " + DocxSupport.MAX_BLOCKS);
        }
    }

    // ------------------------------------------------------------------ 标题

    private void renderHeading(Heading h) {
        int level = Math.max(1, Math.min(6, h.getLevel()));
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(HEADING_BEFORE[level]);
        p.setSpacingAfter(HEADING_AFTER[level]);
        p.setSpacingBetween(1.25);
        p.setKeepNext(true);
        CTPPr ppr = ensurePPr(p);
        if (!ppr.isSetOutlineLvl()) {
            ppr.addNewOutlineLvl().setVal(BigInteger.valueOf(level - 1));
        }
        RunStyle style = new RunStyle(HEADING_FONT, HEADING_LATIN, HEADING_SIZE[level],
                true, false, false, false, false, null);
        String text = h.getText() == null ? "" : h.getText().toString().trim();
        addText(p, style, text);
    }

    // ------------------------------------------------------------------ 段落

    private void renderParagraph(Paragraph para, int depth, boolean quote) {
        XWPFParagraph p = bodyParagraph(depth, quote);
        RunStyle style = quote ? quoteStyle() : bodyStyle();
        renderInline(para, p, style, 0);
        // 空段落保留一个空 run，保证段落不被 Word 当成“空段”删除
        if (p.getRuns().isEmpty()) p.createRun();
    }

    private XWPFParagraph bodyParagraph(int depth, boolean quote) {
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(0);
        p.setSpacingAfter(0);
        p.setSpacingBetween(options.lineSpacing);
        p.setAlignment(ParagraphAlignment.BOTH);
        if (quote) {
            p.setIndentationLeft(720 + depth * 360);
            p.setIndentationRight(360);
            p.setBorderLeft(Borders.SINGLE);
            p.setSpacingAfter(80);
        } else if (depth > 0) {
            p.setIndentationLeft(depth * 360);
        } else if (options.firstLineIndent) {
            p.setIndentationFirstLine(options.firstLineIndentTwips());
        }
        return p;
    }

    // ------------------------------------------------------------------ 行内

    private void renderInline(Node parent, XWPFParagraph p, RunStyle style, int depth) {
        if (depth > 100) return;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) {
            if (n instanceof Text) {
                addText(p, style, n.getChars().toString());
            } else if (n instanceof StrongEmphasis) {
                renderInline(n, p, style.bold(), depth + 1);
            } else if (n instanceof Emphasis) {
                renderInline(n, p, style.italic(), depth + 1);
            } else if (n instanceof Strikethrough) {
                renderInline(n, p, style.strike(), depth + 1);
            } else if (n instanceof Code) {
                addText(p, style.code(), ((Code) n).getText().toString());
            } else if (n instanceof Link) {
                renderLink((Link) n, p, style);
            } else if (n instanceof AutoLink) {
                String text = n.getChars().toString();
                addLinkText(p, text, text);
            } else if (n instanceof Image) {
                String alt = ((Image) n).getText() == null ? "" : ((Image) n).getText().toString();
                addText(p, style, "[图片" + (alt.trim().isEmpty() ? "" : "：" + alt.trim()) + "]");
            } else if (n instanceof SoftLineBreak) {
                addText(p, style, " ");
            } else if (n instanceof HardLineBreak) {
                XWPFRun r = p.createRun();
                applyStyle(r, style);
                r.addBreak();
            } else if (n instanceof HtmlEntity) {
                addText(p, style, n.getChars().toString());
            } else if (n instanceof HtmlInline) {
                // 行内 HTML 不渲染
            } else if (n.getFirstChild() != null) {
                renderInline(n, p, style, depth + 1);
            } else if (n.getChars() != null && !n.getChars().toString().isEmpty()) {
                addText(p, style, n.getChars().toString());
            }
        }
    }

    private void renderLink(Link link, XWPFParagraph p, RunStyle base) {
        String text = link.getText() == null ? "" : link.getText().toString();
        String url = link.getUrl() == null ? "" : link.getUrl().toString();
        if (text.trim().isEmpty()) text = url;
        addLinkText(p, text, url);
    }

    private void addLinkText(XWPFParagraph p, String text, String url) {
        RunStyle linkStyle = new RunStyle(BODY_FONT, BODY_LATIN, options.fontSizePt(),
                false, false, false, true, false, "0563C1");
        XWPFRun run = null;
        if (url != null && !url.trim().isEmpty()) {
            try {
                run = p.createHyperlinkRun(url.trim());
            } catch (RuntimeException ignored) {
                run = null;
            }
        }
        if (run == null) run = p.createRun();
        applyStyle(run, linkStyle);
        run.setText(DocxSupport.sanitizeText(text));
    }

    private void addText(XWPFParagraph p, RunStyle style, String text) {
        if (text == null || text.isEmpty()) return;
        String s = DocxSupport.sanitizeText(text);
        int start = 0;
        for (int i = 0; i <= s.length(); i++) {
            if (i == s.length() || s.charAt(i) == '\n' || s.charAt(i) == '\t') {
                if (i > start) addChunkRuns(p, style, s.substring(start, i));
                if (i < s.length()) {
                    XWPFRun r = p.createRun();
                    applyStyle(r, style);
                    if (s.charAt(i) == '\n') r.addBreak();
                    else r.addTab();
                }
                start = i + 1;
            }
        }
    }

    private void addChunkRuns(XWPFParagraph p, RunStyle style, String text) {
        for (int off = 0; off < text.length(); off += DocxSupport.MAX_RUN_TEXT) {
            int end = Math.min(text.length(), off + DocxSupport.MAX_RUN_TEXT);
            XWPFRun r = p.createRun();
            applyStyle(r, style);
            r.setText(text.substring(off, end));
        }
    }

    private void applyStyle(XWPFRun r, RunStyle style) {
        r.setBold(style.bold);
        if (style.italic) r.setItalic(true);
        if (style.strike) r.setStrikeThrough(true);
        if (style.underline) r.setUnderline(UnderlinePatterns.SINGLE);
        if (style.color != null) r.setColor(style.color);
        r.setFontSize(style.fontSize);
        r.setFontFamily(style.latin, XWPFRun.FontCharRange.ascii);
        r.setFontFamily(style.latin, XWPFRun.FontCharRange.hAnsi);
        r.setFontFamily(style.eastAsia, XWPFRun.FontCharRange.eastAsia);
    }

    // ------------------------------------------------------------------ 列表

    private void renderList(ListBlock list, int depth) throws DocxException {
        boolean bullet = list instanceof BulletList;
        BigInteger numId = newNumId(bullet);
        int index = 0;
        for (Node c = list.getFirstChild(); c != null; c = c.getNext()) {
            if (!(c instanceof ListItem)) continue;
            index++;
            renderListItem((ListItem) c, bullet, numId, depth, index);
        }
    }

    private void renderListItem(ListItem item, boolean bullet, BigInteger numId,
                                int depth, int index) throws DocxException {
        boolean firstParagraph = true;
        for (Node c = item.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof Paragraph) {
                XWPFParagraph p = doc.createParagraph();
                p.setSpacingBefore(0);
                p.setSpacingAfter(0);
                p.setSpacingBetween(options.lineSpacing);
                p.setAlignment(ParagraphAlignment.BOTH);
                p.setIndentationLeft(720 + depth * 360);
                p.setIndentationHanging(360);
                if (firstParagraph && numId != null) {
                    p.setNumID(numId);
                    p.setNumILvl(BigInteger.ZERO);
                } else if (firstParagraph) {
                    addText(p, bodyStyle(), bullet ? "• " : index + ". ");
                } else {
                    p.setIndentationHanging(0);
                    p.setIndentationLeft(1080 + depth * 360);
                }
                renderInline(c, p, bodyStyle(), 0);
                if (p.getRuns().isEmpty()) p.createRun();
                firstParagraph = false;
                bumpBlock();
            } else if (c instanceof BulletList || c instanceof OrderedList) {
                renderList((ListBlock) c, depth + 1);
            } else if (c instanceof FencedCodeBlock || c instanceof IndentedCodeBlock) {
                renderCodeBlock(c, depth + 1);
            } else if (c instanceof BlockQuote) {
                renderBlockQuote((BlockQuote) c, depth + 1);
            } else if (c instanceof TableBlock) {
                renderTable((TableBlock) c);
            } else {
                renderBlock(c, depth + 1);
            }
        }
        if (firstParagraph) {
            // 列表项没有普通段落（只有嵌套列表）：补一个空编号段，保证编号连续
            XWPFParagraph p = doc.createParagraph();
            p.setSpacingBefore(0);
            p.setSpacingAfter(0);
            p.setIndentationLeft(720 + depth * 360);
            p.setIndentationHanging(360);
            if (numId != null) {
                p.setNumID(numId);
                p.setNumILvl(BigInteger.ZERO);
            } else {
                addText(p, bodyStyle(), bullet ? "• " : index + ". ");
            }
            p.createRun();
            bumpBlock();
        }
    }

    private BigInteger newNumId(boolean bullet) throws DocxException {
        try {
            return numbering.addNum(bullet ? bulletAbstract() : decimalAbstract());
        } catch (RuntimeException e) {
            // 编号创建失败时降级为文本前缀，不阻断整篇文档
            return null;
        }
    }

    private BigInteger bulletAbstract() {
        if (bulletAbstract == null) {
            bulletAbstract = createAbstract(true);
        }
        return bulletAbstract;
    }

    private BigInteger decimalAbstract() {
        if (decimalAbstract == null) {
            decimalAbstract = createAbstract(false);
        }
        return decimalAbstract;
    }

    private BigInteger createAbstract(boolean bullet) {
        CTAbstractNum cta = CTAbstractNum.Factory.newInstance();
        cta.setAbstractNumId(BigInteger.valueOf(nextAbstractId));
        CTLvl lvl = cta.addNewLvl();
        lvl.setIlvl(BigInteger.ZERO);
        lvl.addNewNumFmt().setVal(bullet ? STNumberFormat.BULLET : STNumberFormat.DECIMAL);
        lvl.addNewLvlText().setVal(bullet ? "•" : "%1.");
        lvl.addNewStart().setVal(BigInteger.ONE);
        CTPPrGeneral ppr = lvl.addNewPPr();
        CTInd ind = ppr.addNewInd();
        ind.setLeft(BigInteger.valueOf(720));
        ind.setHanging(BigInteger.valueOf(360));
        BigInteger id = numbering.addAbstractNum(new org.apache.poi.xwpf.usermodel.XWPFAbstractNum(cta));
        nextAbstractId++;
        return id;
    }

    private static int maxAbstractId(XWPFNumbering numbering) {
        int max = 0;
        try {
            for (org.apache.poi.xwpf.usermodel.XWPFAbstractNum a : numbering.getAbstractNums()) {
                try {
                    BigInteger id = a.getCTAbstractNum().getAbstractNumId();
                    if (id != null) max = Math.max(max, id.intValue());
                } catch (RuntimeException ignored) { }
            }
        } catch (RuntimeException ignored) { }
        return max + 1;
    }

    // ------------------------------------------------------------------ 代码块 / 引用 / 分隔线

    private void renderCodeBlock(Node code, int depth) {
        String raw = code instanceof ContentNode
                ? ((ContentNode) code).getContentChars().toString() : code.getChars().toString();
        String text = DocxSupport.sanitizeText(raw);
        String[] lines = text.split("\n", -1);
        RunStyle style = new RunStyle(CODE_FONT, CODE_FONT, Math.max(8, options.fontSizePt() - 2),
                false, false, false, false, true, "333333");
        for (String line : lines) {
            XWPFParagraph p = doc.createParagraph();
            p.setSpacingBefore(0);
            p.setSpacingAfter(0);
            p.setSpacingBetween(1.0);
            p.setIndentationLeft(360 + depth * 360);
            CTPPr ppr = ensurePPr(p);
            if (!ppr.isSetShd()) {
                ppr.addNewShd().setVal(STShd.CLEAR);
                ppr.getShd().setFill("F2F2F2");
            }
            if (!line.isEmpty()) addText(p, style, line);
            else p.createRun();
        }
    }

    private void renderBlockQuote(BlockQuote quote, int depth) throws DocxException {
        for (Node c = quote.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof Paragraph) {
                renderParagraph((Paragraph) c, depth + 1, true);
                bumpBlock();
            } else if (c instanceof BulletList || c instanceof OrderedList) {
                renderList((ListBlock) c, depth + 1);
            } else {
                renderBlock(c, depth + 1);
            }
        }
    }

    private void renderThematicBreak(int depth) {
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(120);
        p.setSpacingAfter(120);
        p.setIndentationLeft(depth * 360);
        p.setBorderBottom(Borders.SINGLE);
        p.createRun();
    }

    // ------------------------------------------------------------------ 表格

    private void renderTable(TableBlock block) throws DocxException {
        List<TableRow> rows = new ArrayList<TableRow>();
        boolean hasHead = false;
        for (Node c = block.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof TableHead) {
                hasHead = true;
                collectRows((TableHead) c, rows);
            } else if (c instanceof TableBody) {
                collectRows((TableBody) c, rows);
            } else if (c instanceof TableRow) {
                rows.add((TableRow) c);
            }
        }
        if (rows.isEmpty()) return;
        if (rows.size() > DocxSupport.MAX_TABLE_ROWS) {
            throw new DocxException("表格行数超过上限 " + DocxSupport.MAX_TABLE_ROWS
                    + "（实际 " + rows.size() + " 行）");
        }
        int cols = 0;
        for (TableRow row : rows) cols = Math.max(cols, tableCells(row).size());
        if (cols == 0) return;
        if (cols > DocxSupport.MAX_TABLE_COLS) {
            throw new DocxException("表格列数超过上限 " + DocxSupport.MAX_TABLE_COLS
                    + "（实际 " + cols + " 列）");
        }

        XWPFTable table = doc.createTable(rows.size(), cols);
        table.setWidth("100%");
        table.setCellMargins(80, 80, 80, 80);
        table.setTopBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        table.setBottomBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        table.setLeftBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        table.setRightBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        table.setInsideHBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        table.setInsideVBorder(XWPFTable.XWPFBorderType.SINGLE, 4, 0, "BFBFBF");
        if (hasHead && table.getNumberOfRows() > 0) {
            table.getRow(0).setRepeatHeader(true);
        }

        RunStyle cellStyle = new RunStyle(BODY_FONT, BODY_LATIN,
                Math.max(9, options.fontSizePt() - 1), false, false, false, false, false, null);
        RunStyle headStyle = new RunStyle(BODY_FONT, BODY_LATIN,
                Math.max(9, options.fontSizePt() - 1), true, false, false, false, false, null);

        for (int r = 0; r < rows.size(); r++) {
            TableRow source = rows.get(r);
            XWPFTableRow target = table.getRow(r);
            List<TableCell> cells = tableCells(source);
            boolean header = hasHead && r == 0;
            for (int c = 0; c < cols; c++) {
                XWPFTableCell cell = target.getCell(c);
                if (cell == null) continue;
                XWPFParagraph cp = cellParagraph(cell);
                if (header) {
                    cell.setColor("D9E2F3");
                    cell.setVerticalAlignment(XWPFTableCell.XWPFVertAlign.CENTER);
                }
                if (c < cells.size()) {
                    String cellText = cells.get(c).getText() == null
                            ? "" : cells.get(c).getText().toString();
                    if (cellText.length() > DocxSupport.MAX_CELL_TEXT) {
                        throw new DocxException("表格第 " + (r + 1) + " 行第 " + (c + 1)
                                + " 列文本超过 " + DocxSupport.MAX_CELL_TEXT + " 字符");
                    }
                    renderInline(cells.get(c), cp, header ? headStyle : cellStyle, 0);
                }
                if (cp.getRuns().isEmpty()) cp.createRun();
            }
        }
    }

    private static void collectRows(Node parent, List<TableRow> rows) {
        for (Node c = parent.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof TableRow) rows.add((TableRow) c);
        }
    }

    private static List<TableCell> tableCells(TableRow row) {
        List<TableCell> cells = new ArrayList<TableCell>();
        for (Node c = row.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof TableCell) cells.add((TableCell) c);
        }
        return cells;
    }

    private XWPFParagraph cellParagraph(XWPFTableCell cell) {
        List<XWPFParagraph> ps = cell.getParagraphs();
        XWPFParagraph p;
        if (ps.isEmpty()) {
            p = cell.addParagraph();
        } else {
            p = ps.get(0);
            for (int i = ps.size() - 1; i >= 1; i--) cell.removeParagraph(i);
        }
        for (int i = p.getRuns().size() - 1; i >= 0; i--) p.removeRun(i);
        p.setSpacingBefore(0);
        p.setSpacingAfter(0);
        p.setSpacingBetween(1.15);
        return p;
    }

    // ------------------------------------------------------------------ 样式

    private RunStyle bodyStyle() {
        return new RunStyle(BODY_FONT, BODY_LATIN, options.fontSizePt(),
                false, false, false, false, false, null);
    }

    private RunStyle quoteStyle() {
        return new RunStyle(BODY_FONT, BODY_LATIN, options.fontSizePt(),
                false, true, false, false, false, "595959");
    }

    private static CTPPr ensurePPr(XWPFParagraph p) {
        CTP ctp = p.getCTP();
        return ctp.isSetPPr() ? ctp.getPPr() : ctp.addNewPPr();
    }

    private static final class RunStyle {
        final String eastAsia;
        final String latin;
        final int fontSize;
        final boolean bold;
        final boolean italic;
        final boolean strike;
        final boolean underline;
        final boolean code;
        final String color;

        RunStyle(String eastAsia, String latin, int fontSize, boolean bold, boolean italic,
                 boolean strike, boolean underline, boolean code, String color) {
            this.eastAsia = eastAsia;
            this.latin = latin;
            this.fontSize = fontSize;
            this.bold = bold;
            this.italic = italic;
            this.strike = strike;
            this.underline = underline;
            this.code = code;
            this.color = color;
        }

        RunStyle bold() {
            return new RunStyle(eastAsia, latin, fontSize, true, italic, strike, underline, code, color);
        }

        RunStyle italic() {
            return new RunStyle(eastAsia, latin, fontSize, bold, true, strike, underline, code, color);
        }

        RunStyle strike() {
            return new RunStyle(eastAsia, latin, fontSize, bold, italic, true, underline, code, color);
        }

        RunStyle code() {
            return new RunStyle(CODE_FONT, CODE_FONT, Math.max(8, fontSize - 1), bold, italic,
                    strike, underline, true, "C7254E");
        }
    }
}
