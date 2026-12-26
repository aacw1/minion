package com.minion.core.agent;

import java.util.ArrayList;
import java.util.List;

/** 任务清单（会话内状态） */
public class TodoList {

    public static class TodoItem {
        public String text;
        public boolean done;

        public TodoItem() { }

        public TodoItem(String text, boolean done) {
            this.text = text;
            this.done = done;
        }
    }

    public final List<TodoItem> items = new ArrayList<TodoItem>();

    /** 清空全部任务（原地清理：/new 复用实例，工具持有的引用保持有效） */
    public synchronized void clear() {
        items.clear();
    }

    public synchronized void replace(List<TodoItem> newItems) {
        if (newItems == null) {
            items.clear();
            return;
        }
        // 生产恢复会把同一个 TodoList 交给 restoreSession（session == saved），
        // 必须先快照再 clear，否则 addAll 读到的就是刚被清空的自身列表。
        List<TodoItem> copy = new ArrayList<TodoItem>(newItems);
        items.clear();
        items.addAll(copy);
    }

    public synchronized boolean markDone(int index) {
        if (index < 0 || index >= items.size()) return false;
        items.get(index).done = true;
        return true;
    }

    public synchronized String render() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            TodoItem item = items.get(i);
            sb.append("- ").append(item.done ? "[x]" : "[ ]")
              .append(' ').append(item.text).append('\n');
        }
        return sb.toString();
    }

    /** FX 线程安全读取任务快照，避免与工具线程的 replace/markDone 并发遍历同一个 ArrayList。 */
    public synchronized List<TodoItem> snapshot() {
        return new ArrayList<TodoItem>(items);
    }
}
