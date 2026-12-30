package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TodoListTest {

    @Test
    public void replaceWithOwnItemsDoesNotClearThem() {
        TodoList todos = new TodoList();
        todos.items.add(new TodoList.TodoItem("保留任务", true));
        todos.replace(todos.items); // 生产 restoreSession 对同一实例的真实调用形态
        assertEquals(1, todos.items.size());
        assertEquals("保留任务", todos.items.get(0).text);
    }

    @Test
    public void replaceCopiesInputSoLaterMutationIsIndependent() {
        TodoList todos = new TodoList();
        java.util.List<TodoList.TodoItem> source = new java.util.ArrayList<TodoList.TodoItem>(
                Arrays.asList(new TodoList.TodoItem("a", false)));
        todos.replace(source);
        source.clear();
        assertEquals(1, todos.items.size());
    }

    @Test
    public void dismissCompleted_onlyWhenEveryItemDone() {
        TodoList todos = new TodoList();
        assertFalse("空清单不算完成", todos.dismissCompleted());

        todos.replace(Arrays.asList(
                new TodoList.TodoItem("A", true), new TodoList.TodoItem("B", false)));
        assertFalse("仍有未完成任务时不得收起", todos.dismissCompleted());
        assertFalse(todos.isDismissed());

        todos.replace(Arrays.asList(
                new TodoList.TodoItem("A", true), new TodoList.TodoItem("B", true)));
        assertTrue(todos.dismissCompleted());
        assertTrue(todos.isDismissed());
        assertEquals("收起只影响显示，不清空任务记录", 2, todos.items.size());
        assertFalse("重复收起幂等", todos.dismissCompleted());
    }

    @Test
    public void replaceAfterDismiss_reopensList() {
        TodoList todos = new TodoList();
        todos.replace(Arrays.asList(new TodoList.TodoItem("A", true)));
        todos.dismissCompleted();
        assertTrue(todos.isDismissed());
        todos.replace(Arrays.asList(new TodoList.TodoItem("B", false)));
        assertFalse("TodoWrite 再次写入应重新显示进度栏", todos.isDismissed());
    }

    @Test
    public void restoreFrom_preservesItemsAndDismissedState() {
        TodoList saved = new TodoList();
        saved.replace(Arrays.asList(new TodoList.TodoItem("A", true)));
        saved.dismissCompleted();

        TodoList target = new TodoList();
        target.replace(Arrays.asList(new TodoList.TodoItem("旧任务", false)));
        target.restoreFrom(saved);
        assertTrue("恢复后不能把已收起的完成清单重新弹出来", target.isDismissed());
        assertEquals(1, target.items.size());
        assertEquals("A", target.items.get(0).text);
        assertTrue(target.items.get(0).done);
    }

    @Test
    public void clear_resetsDismissedState() {
        TodoList todos = new TodoList();
        todos.replace(Arrays.asList(new TodoList.TodoItem("A", true)));
        todos.dismissCompleted();
        todos.clear();
        assertFalse(todos.isDismissed());
        assertEquals(0, todos.items.size());
    }

    @Test
    public void emptyReplaceAfterCompleted_isDeferredUntilUserMessage() {
        TodoList todos = new TodoList();
        todos.replace(Arrays.asList(new TodoList.TodoItem("A", true)));
        todos.replace(java.util.Collections.<TodoList.TodoItem>emptyList()); // 模拟模型收尾时清空
        assertEquals("用户未发新消息时不得因模型清空而丢掉已完成清单", 1, todos.items.size());
        assertTrue(todos.items.get(0).done);
        assertFalse(todos.isDismissed());

        assertTrue(todos.dismissCompleted()); // 用户下一条消息：收起
        todos.replace(java.util.Collections.<TodoList.TodoItem>emptyList());
        assertEquals("收起后允许真正清空", 0, todos.items.size());
    }

    @Test
    public void emptyReplaceAfterIncomplete_stillClears() {
        TodoList todos = new TodoList();
        todos.replace(Arrays.asList(new TodoList.TodoItem("A", false)));
        todos.replace(java.util.Collections.<TodoList.TodoItem>emptyList());
        assertEquals(0, todos.items.size());
        assertFalse(todos.isDismissed());
    }
}
