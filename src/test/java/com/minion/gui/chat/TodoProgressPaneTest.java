package com.minion.gui.chat;

import com.minion.core.agent.TodoList;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Todo 进度栏可见性纯逻辑（不启动 JavaFX toolkit） */
public class TodoProgressPaneTest {

    @Test
    public void shouldShow_hidesDismissedCompletedList() {
        java.util.List<TodoList.TodoItem> items = Collections.singletonList(
                new TodoList.TodoItem("A", true));
        assertFalse("已完成且被后续用户消息收起时不得显示旧进度条",
                TodoProgressPane.shouldShow(items, true));
    }

    @Test
    public void shouldShow_hidesEmptyOrNullItems() {
        assertFalse(TodoProgressPane.shouldShow(null, false));
        assertFalse(TodoProgressPane.shouldShow(Collections.<TodoList.TodoItem>emptyList(), false));
    }

    @Test
    public void shouldShow_showsActiveOrCompletedButNotDismissedList() {
        java.util.List<TodoList.TodoItem> pending = Collections.singletonList(
                new TodoList.TodoItem("A", false));
        java.util.List<TodoList.TodoItem> completed = Collections.singletonList(
                new TodoList.TodoItem("A", true));
        assertTrue(TodoProgressPane.shouldShow(pending, false));
        assertTrue("本轮刚完成、尚未被新消息收起时仍显示「全部完成」",
                TodoProgressPane.shouldShow(completed, false));
    }
}
