package com.minion.core.tools.docx;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;

import java.util.ArrayList;
import java.util.List;

/**
 * 在 .docx 正文段落/表格单元格中做纯文本查找替换。
 * 尽量保留 run 级格式：匹配位于单个 run 时只改该 run；跨 run 时把替换文本写入起始 run、
 * 清空中间 run、保留结束 run 的后缀。跨换行/制表符且跨 run 的匹配不支持（返回 false）。
 */
public final class DocxTextReplace {

    private DocxTextReplace() { }

    /** 返回实际替换次数；最多替换 maxHits 处 */
    public static int replace(XWPFDocument doc, String find, String replacement,
                              boolean all, boolean matchCase, int maxHits) {
        if (find == null || find.isEmpty() || maxHits <= 0) return 0;
        int[] count = {0};
        for (XWPFParagraph p : doc.getParagraphs()) {
            if (count[0] >= maxHits) return count[0];
            replaceInParagraph(p, find, replacement, all, matchCase, maxHits, count);
        }
        for (XWPFTable table : doc.getTables()) {
            if (count[0] >= maxHits) return count[0];
            replaceInTable(table, find, replacement, all, matchCase, maxHits, count);
        }
        return count[0];
    }

    private static void replaceInTable(XWPFTable table, String find, String replacement,
                                       boolean all, boolean matchCase, int maxHits, int[] count) {
        for (XWPFTableRow row : table.getRows()) {
            for (XWPFTableCell cell : row.getTableCells()) {
                if (count[0] >= maxHits) return;
                for (XWPFParagraph p : cell.getParagraphs()) {
                    if (count[0] >= maxHits) return;
                    replaceInParagraph(p, find, replacement, all, matchCase, maxHits, count);
                }
                for (XWPFTable nested : cell.getTables()) {
                    if (count[0] >= maxHits) return;
                    replaceInTable(nested, find, replacement, all, matchCase, maxHits, count);
                }
            }
        }
    }

    private static void replaceInParagraph(XWPFParagraph p, String find, String replacement,
                                           boolean all, boolean matchCase, int maxHits, int[] count) {
        int from = 0;
        while (count[0] < maxHits) {
            String full = paragraphText(p);
            int idx = indexOf(full, find, from, matchCase);
            if (idx < 0) return;
            boolean done = replaceRange(p, full, idx, idx + find.length(), replacement, matchCase);
            if (!done) return;
            count[0]++;
            if (!all) return;
            // 从替换文本之后继续，避免 replacement 含 find 时反复命中同一处
            from = idx + replacement.length();
        }
    }

    private static String paragraphText(XWPFParagraph p) {
        StringBuilder sb = new StringBuilder();
        for (XWPFRun run : p.getRuns()) {
            String t = run.text();
            if (t != null) sb.append(t);
        }
        return sb.toString();
    }

    private static int indexOf(String haystack, String needle, int from, boolean matchCase) {
        if (needle.isEmpty()) return -1;
        int max = haystack.length() - needle.length();
        for (int i = Math.max(0, from); i <= max; i++) {
            if (haystack.regionMatches(!matchCase, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    /**
     * 把 [start,end) 替换为 replacement。
     * @return false 表示该匹配无法安全替换（跨 run 且含换行/制表符）
     */
    private static boolean replaceRange(XWPFParagraph p, String full, int start, int end,
                                        String replacement, boolean matchCase) {
        List<XWPFRun> runs = new ArrayList<XWPFRun>(p.getRuns());
        int startRun = -1;
        int startOff = 0;
        int endRun = -1;
        int endOff = 0;
        int pos = 0;
        for (int i = 0; i < runs.size(); i++) {
            String t = runs.get(i).text();
            int len = t == null ? 0 : t.length();
            if (startRun < 0 && start < pos + len) {
                startRun = i;
                startOff = start - pos;
            }
            if (startRun >= 0 && end <= pos + len) {
                endRun = i;
                endOff = end - pos;
                break;
            }
            pos += len;
        }
        if (startRun < 0 || endRun < 0) return false;

        if (startRun == endRun) {
            String text = runs.get(startRun).text();
            if (text == null) text = "";
            String updated = text.substring(0, startOff) + replacement + text.substring(endOff);
            setRunText(runs.get(startRun), updated);
            return true;
        }

        // 跨 run：若匹配内容包含换行/制表符，清空中间 run 时会留下 br/tab，放弃更安全
        String matched = full.substring(start, end);
        if (matched.indexOf('\n') >= 0 || matched.indexOf('\t') >= 0) return false;

        String startText = runs.get(startRun).text();
        if (startText == null) startText = "";
        setRunText(runs.get(startRun), startText.substring(0, startOff) + replacement);
        for (int i = startRun + 1; i < endRun; i++) {
            setRunText(runs.get(i), "");
        }
        String endText = runs.get(endRun).text();
        if (endText == null) endText = "";
        setRunText(runs.get(endRun), endText.substring(endOff));
        return true;
    }

    /** 清空 run 的全部文本节点，再按 \n / \t 重建（保留 rPr 与 run 级格式） */
    private static void setRunText(XWPFRun run, String text) {
        CTR ctr = run.getCTR();
        while (ctr.sizeOfTArray() > 0) ctr.removeT(0);
        while (ctr.sizeOfBrArray() > 0) ctr.removeBr(0);
        while (ctr.sizeOfTabArray() > 0) ctr.removeTab(0);
        while (ctr.sizeOfCrArray() > 0) ctr.removeCr(0);
        if (text == null || text.isEmpty()) return;
        int start = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || text.charAt(i) == '\n' || text.charAt(i) == '\t') {
                if (i > start) run.setText(text.substring(start, i));
                if (i < text.length()) {
                    if (text.charAt(i) == '\n') run.addBreak();
                    else run.addTab();
                }
                start = i + 1;
            }
        }
    }
}
