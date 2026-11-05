package com.minion.gui;

import com.minion.core.config.WorkspaceConfig;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 无工作空间空状态判定（纯函数；不初始化 JavaFX toolkit） */
public class MainWindowWorkspaceEmptyTest {

    @Test
    public void nullList_showsEmptyState() {
        assertTrue(MainWindow.showWorkspaceEmptyState(null));
    }

    @Test
    public void emptyList_showsEmptyState() {
        assertTrue(MainWindow.showWorkspaceEmptyState(new ArrayList<WorkspaceConfig>()));
    }

    @Test
    public void anyWorkspace_hidesEmptyState() {
        List<WorkspaceConfig> list = new ArrayList<WorkspaceConfig>();
        list.add(new WorkspaceConfig("p", "D:/p", null, null));
        assertFalse(MainWindow.showWorkspaceEmptyState(list));
    }
}
