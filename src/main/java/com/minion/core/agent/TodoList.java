package com.minion.core.agent;

import java.util.ArrayList;
import java.util.List;

/** 任务清单（会话内状态；dismissed 标记已完成清单是否被用户后续消息收起） */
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
    /** 已完成清单被用户的下一条消息收起（保留内容，TodoWrite 再次写入会重新显示）。 */
    private boolean dismissed;

    /** 清空全部任务（原地清理：/new 复用实例，工具持有的引用保持有效） */
    public synchronized void clear() {
        items.clear();
        dismissed = false;
    }

    public synchronized void replace(List<TodoItem> newItems) {
        if (newItems == null || newItems.isEmpty()) {
            // 全部完成的清单由「用户下一条消息」收起，不因模型收尾时传空 items 提前消失：
            // 一旦清空，UI 只能隐藏，无法再展示已完成任务；真正收起/清空走 dismissCompleted 或会话重置。
            if (!dismissed && !items.isEmpty() && allDone()) return;
            items.clear();
            dismissed = false;
            return;
        }
        // 生产恢复会把同一个 TodoList 交给 restoreSession（session == saved），
        // 必须先快照再 clear，否则 addAll 读到的就是刚被清空的自身列表。
        List<TodoItem> copy = new ArrayList<TodoItem>(newItems);
        items.clear();
        items.addAll(copy);
        dismissed = false; // create/update 是一次新的写入：收起态解除，重新展示
    }

    public synchronized boolean markDone(int index) {
        if (index < 0 || index >= items.size()) return false;
        TodoItem item = items.get(index);
        if (!item.done) {
            item.done = true;
            dismissed = false; // 有实际进度变化才视为重新激活，重复 mark 不把已收起清单弹出来
        }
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

    /**
     * 用户继续发送消息时调用：仅当清单非空且全部完成时收起；仍有未完成任务则保留。
     * 不删除 items，避免丢失任务记录；后续 TodoWrite 写入会通过 replace 重新显示。
     */
    public synchronized boolean dismissCompleted() {
        if (dismissed || items.isEmpty()) return false;
        if (!allDone()) return false;
        dismissed = true;
        return true;
    }

    private boolean allDone() {
        for (TodoItem item : items) {
            if (!item.done) return false;
        }
        return true;
    }

    /** 是否已被收起（UI 用它隐藏已完成进度栏，而不是清空数据）。 */
    public synchronized boolean isDismissed() {
        return dismissed;
    }

    /** 恢复会话时整体装载 items 与 dismissed，且保持当前实例被 TodoWriteTool 持有的引用有效。 */
    public synchronized void restoreFrom(TodoList saved) {
        if (saved == null) {
            clear();
            return;
        }
        List<TodoItem> copy = saved.snapshot();
        boolean wasDismissed = saved.isDismissed();
        items.clear();
        items.addAll(copy);
        dismissed = wasDismissed;
    }
}
