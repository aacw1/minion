package com.minion.gui.sidebar;

/**
 * 左侧栏高度换算（纯函数，不依赖 JavaFX 控件，便于单测）：
 * 会话区 61.8% / 工作空间区 38.2% 的黄金比例，工作空间按 38px 固定整行取整。
 */
public final class WorkspaceSidebarMetrics {

    /** 工作空间单行固定高度（与 WorkspaceListView.setFixedCellSize 一致） */
    public static final double ROW_HEIGHT = 38;
    /** 工作空间区块除列表外的固定开销：标题行 32 + 标题与列表间距 6 */
    private static final double CHROME_HEIGHT = 38;
    /** 列表上下留白（沿用原按内容算高度时的 +4） */
    private static final double LIST_INSET = 4;
    /** 工作空间区块（含标题行）占两区块可用总高度的 38.2%，会话区占 61.8% */
    private static final double GOLDEN_WORKSPACE_SHARE = 0.382;

    private WorkspaceSidebarMetrics() {
    }

    /**
     * 黄金比例下能完整显示的整行数：工作空间区块目标高度（可用高度 × 0.382）扣除
     * 标题行/间距/列表留白后除以固定行高并四舍五入，最少 1 行。
     *
     * @param availableHeight 侧栏两区块可用总高度（侧栏高 − 上下 padding − 区块间距）
     */
    public static int goldenRows(double availableHeight) {
        double listHeight = Math.max(0, availableHeight) * GOLDEN_WORKSPACE_SHARE - CHROME_HEIGHT - LIST_INSET;
        return Math.max(1, (int) Math.round(listHeight / ROW_HEIGHT));
    }

    /**
     * 黄金比例下的列表目标高度：只要工作空间非空，就固定占黄金份额换算出的整行数
     * （默认 1280×760 下 6 行）——条数少时下方留白，条数多时列表内部滚动；
     * 空列表仍按 1 行占位（空态提示叠加其上）。
     */
    public static double goldenListHeight(double availableHeight, int workspaceCount) {
        int rows = workspaceCount <= 0 ? 1 : goldenRows(availableHeight);
        return rows * ROW_HEIGHT + LIST_INSET;
    }
}
