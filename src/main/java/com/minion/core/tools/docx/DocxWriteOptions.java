package com.minion.core.tools.docx;

/** DocxWrite / DocxEdit 追加时的排版选项（正文由固定中文字体排版，仅暴露常用可调项）。 */
public final class DocxWriteOptions {

    public double fontSize = 11.0;
    public double lineSpacing = 1.5;
    public boolean firstLineIndent = true;

    public static DocxWriteOptions defaults() {
        return new DocxWriteOptions();
    }

    /** 首行缩进 2 字符（1pt = 20twips） */
    public int firstLineIndentTwips() {
        return (int) Math.round(fontSize * 2 * 20);
    }

    public int fontSizePt() {
        return (int) Math.round(fontSize);
    }
}
