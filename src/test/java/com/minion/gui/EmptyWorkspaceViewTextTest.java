package com.minion.gui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** 空状态文案与设计稿逐字一致（纯常量断言，不初始化 JavaFX toolkit） */
public class EmptyWorkspaceViewTextTest {

    @Test
    public void copy_matchesApprovedDesign() {
        assertEquals("先创建一个工作空间", EmptyWorkspaceView.TITLE);
        assertEquals("工作空间决定了 minion 能在哪里读写文件", EmptyWorkspaceView.SUBTITLE);
        assertEquals("需要读写的文件，需要放进工作空间目录", EmptyWorkspaceView.POINT_FILES);
        assertEquals("所有输出的文件也都会写在这个目录", EmptyWorkspaceView.POINT_OUTPUT);
        assertEquals("新建工作空间", EmptyWorkspaceView.BUTTON_CREATE);
        assertEquals("项目路径须为已存在的文件夹", EmptyWorkspaceView.NOTE);
    }
}
