package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.TodoList;

/** 任务清单跟踪：每次提交完整 items（{text, done}），整体替换。 */
public class TodoWriteTool implements Tool {

    private final TodoList list;

    public TodoWriteTool(TodoList list) { this.list = list; }

    @Override
    public String name() { return "TodoWrite"; }

    @Override
    public String description() {
        return "整体更新任务清单：传入完整 items，每项为 {text, done}；每次调用都会用本次 items 替换旧清单，"
                + "完成项设 done=true。任务全部完成后清单会保留到用户下一条消息。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", "提交完整任务清单");

        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject itemProps = new JsonObject();
        JsonObject text = new JsonObject();
        text.addProperty("type", "string");
        text.addProperty("description", "任务内容");
        itemProps.add("text", text);
        JsonObject done = new JsonObject();
        done.addProperty("type", "boolean");
        done.addProperty("description", "是否已完成，默认 false");
        itemProps.add("done", done);
        item.add("properties", itemProps);
        JsonArray itemRequired = new JsonArray();
        itemRequired.add("text");
        item.add("required", itemRequired);

        JsonObject items = new JsonObject();
        items.addProperty("type", "array");
        items.addProperty("description", "完整任务列表；每项 {text, done}，完成项设 done=true");
        items.add("items", item);

        JsonObject props = new JsonObject();
        props.add("items", items);
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("items");
        schema.add("required", required);
        return schema;
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null || !args.has("items") || !args.get("items").isJsonArray()) {
            return ToolResult.error("缺少 items 参数（完整任务数组，每项 {text, done}）");
        }
        JsonArray arr = args.getAsJsonArray("items");
        java.util.List<TodoList.TodoItem> items = new java.util.ArrayList<TodoList.TodoItem>();
        for (int i = 0; i < arr.size(); i++) {
            com.google.gson.JsonElement el = arr.get(i);
            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                // 容错：兼容模型偶尔把 items 简化为字符串数组
                items.add(new TodoList.TodoItem(el.getAsString(), false));
            } else if (el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                items.add(new TodoList.TodoItem(
                        o.has("text") ? o.get("text").getAsString() : "",
                        o.has("done") && o.get("done").getAsBoolean()));
            } else {
                return ToolResult.error("items[" + i + "] 格式错误：每项应为 {text, done}");
            }
        }
        list.replace(items);
        return ToolResult.success("任务清单:\n" + list.render());
    }
}
