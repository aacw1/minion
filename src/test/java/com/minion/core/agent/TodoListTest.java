package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;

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
}
