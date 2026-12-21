package com.minion.gui.sidebar;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 侧栏黄金比例高度换算（纯函数，不初始化 JavaFX toolkit） */
public class WorkspaceSidebarHeightTest {

    /** 标题栏 48 + 侧栏上下 padding 8+10 + 两区块间距 2：窗口高到两区块可用高度的换算 */
    private static double available(double windowHeight) {
        return windowHeight - 48 - 8 - 10 - 2;
    }

    @Test
    public void defaultWindow_showsSixFullWorkspaceRows() {
        // 默认启动窗口 1280×760：可用 692，黄金份额 692×0.382=264.3 → 扣除固定开销 42 约 5.85 行 → 取整 6 行
        double u = available(760);
        assertEquals(692.0, u, 0.001);
        assertEquals(6, WorkspaceSidebarMetrics.goldenRows(u));
        assertEquals(232.0, WorkspaceSidebarMetrics.goldenListHeight(u, 20), 0.001);
        // 工作空间区块 = 标题行 32 + 间距 6 + 列表 232 = 270；会话区 = 692 − 270 = 422
        // 422 / 270 = 1.563 : 1，会话占多且接近 1.618 : 1 的黄金比例
        double workspaceBlock = 32 + 6 + WorkspaceSidebarMetrics.goldenListHeight(u, 20);
        double sessionBlock = u - workspaceBlock;
        assertEquals(270.0, workspaceBlock, 0.001);
        assertEquals(422.0, sessionBlock, 0.001);
        assertTrue("会话区必须大于工作空间区", sessionBlock > workspaceBlock);
        assertEquals(1.618, sessionBlock / workspaceBlock, 0.06);
    }

    @Test
    public void smallerWindow_showsFiveRows() {
        // 最小窗口 640 高：可用 572，黄金份额 218.5 → 4.64 行 → 取整 5 行
        assertEquals(5, WorkspaceSidebarMetrics.goldenRows(available(640)));
        assertEquals(194.0, WorkspaceSidebarMetrics.goldenListHeight(available(640), 20), 0.001);
    }

    @Test
    public void largerWindows_scaleRowsWithGoldenShare() {
        // 960 高窗口：可用 892，黄金份额 340.7 → 7.86 行 → 8 行
        assertEquals(8, WorkspaceSidebarMetrics.goldenRows(available(960)));
        assertEquals(308.0, WorkspaceSidebarMetrics.goldenListHeight(available(960), 20), 0.001);
        // 1080p 屏手动最大化（可视高 1040）：可用 972 → 8.65 行 → 9 行
        assertEquals(9, WorkspaceSidebarMetrics.goldenRows(available(1040)));
        assertEquals(346.0, WorkspaceSidebarMetrics.goldenListHeight(available(1040), 20), 0.001);
    }

    @Test
    public void nonEmptyList_keepsGoldenShare_emptyListKeepsOneRow() {
        double u = available(760);
        assertEquals(42.0, WorkspaceSidebarMetrics.goldenListHeight(u, 0), 0.001);   // 空态仍占 1 行
        // 非空即占黄金份额（6 行）：1 个或 5 个时下方留白，不因内容少而缩小工作空间区块
        assertEquals(232.0, WorkspaceSidebarMetrics.goldenListHeight(u, 1), 0.001);
        assertEquals(232.0, WorkspaceSidebarMetrics.goldenListHeight(u, 5), 0.001);
    }

    @Test
    public void tooManyWorkspaces_capAtGoldenRows() {
        double u = available(760);
        assertEquals(232.0, WorkspaceSidebarMetrics.goldenListHeight(u, 6), 0.001);
        assertEquals(232.0, WorkspaceSidebarMetrics.goldenListHeight(u, 30), 0.001); // 超出内部滚动
    }

    @Test
    public void degenerateHeight_alwaysAtLeastOneRow() {
        assertEquals(1, WorkspaceSidebarMetrics.goldenRows(0));
        assertEquals(1, WorkspaceSidebarMetrics.goldenRows(-100));
        assertEquals(42.0, WorkspaceSidebarMetrics.goldenListHeight(0, 20), 0.001);
    }
}
