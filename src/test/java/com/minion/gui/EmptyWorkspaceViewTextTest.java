package com.minion.gui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** 空状态文案与设计稿逐字一致（纯常量断言，不初始化 JavaFX toolkit） */
public class EmptyWorkspaceViewTextTest {

    @Test
    public void copy_matchesApprovedDesign() {
        assertEquals("开始使用", EmptyWorkspaceView.EYEBROW);
        assertEquals("还没有工作空间", EmptyWorkspaceView.TITLE);
        assertEquals("工作空间是 minion 的文件边界 —— 读取、写入和所有输出都发生在它指向的项目目录里。",
                EmptyWorkspaceView.LEAD);
        assertEquals("选择一个已存在的项目文件夹作为工作空间", EmptyWorkspaceView.POINT_DIRECTORY);
        assertEquals("可填项目主说明文件与技能目录（可选）", EmptyWorkspaceView.POINT_OPTIONAL);
        assertEquals("首个工作空间自动成为当前工作空间", EmptyWorkspaceView.POINT_CURRENT);
        assertEquals("新建工作空间", EmptyWorkspaceView.BUTTON_CREATE);
        assertEquals("所有文件读写都限制在工作空间目录内", EmptyWorkspaceView.NOTE);
    }
}
