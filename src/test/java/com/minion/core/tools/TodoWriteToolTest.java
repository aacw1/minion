package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TodoList;
import org.junit.Test;

import static org.junit.Assert.*;

public class TodoWriteToolTest {

    private final TodoList list = new TodoList();
    private final TodoWriteTool tool = new TodoWriteTool(list);

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    @Test
    public void update_replacesWholeList() {
        ToolResult r = tool.execute(args("{\"items\":[{\"text\":\"任务A\",\"done\":false},{\"text\":\"任务B\",\"done\":true}]}"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output.contains("- [ ] 任务A"));
        assertTrue(r.output.contains("- [x] 任务B"));
        assertEquals(2, list.items.size());

        ToolResult r2 = tool.execute(args("{\"items\":[{\"text\":\"任务A\",\"done\":true},{\"text\":\"任务B\",\"done\":true}]}"));
        assertTrue(r2.output, r2.ok);
        assertTrue(list.items.get(0).done);
        assertEquals(2, list.items.size());
    }

    /** schema 只保留 items（每项 {text, done}），不再暴露 action/index。 */
    @Test
    public void schema_onlyItemsAndRequired() {
        JsonObject s = tool.schema();
        JsonObject props = s.getAsJsonObject("properties");
        assertFalse("不再有 action", props.has("action"));
        assertFalse("不再有 index", props.has("index"));
        assertEquals(1, props.size());
        JsonObject items = props.getAsJsonObject("items");
        assertEquals("array", items.get("type").getAsString());
        JsonObject item = items.getAsJsonObject("items");
        assertEquals("object", item.get("type").getAsString());
        assertTrue(item.getAsJsonObject("properties").has("text"));
        assertTrue(item.getAsJsonObject("properties").has("done"));
        assertEquals("items", s.getAsJsonArray("required").get(0).getAsString());
        assertTrue(tool.description().contains("完整 items"));
        assertTrue(tool.description().contains("done=true"));
    }

    @Test
    public void missingItems_isActionableError() {
        ToolResult r = tool.execute(args("{}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("缺少 items"));
        assertTrue(list.items.isEmpty());
    }

    @Test
    public void itemsAsStringList_tolerated() {
        ToolResult r = tool.execute(args("{\"items\":[\"任务A\",\"任务B\"]}"));
        assertTrue(r.ok);
        assertEquals(2, list.items.size());
        assertEquals("任务A", list.items.get(0).text);
        assertFalse(list.items.get(0).done);
    }

    @Test
    public void writeAfterDismiss_reopensList() {
        tool.execute(args("{\"items\":[{\"text\":\"任务A\",\"done\":true}]}"));
        assertTrue(list.dismissCompleted());
        assertTrue(list.isDismissed());

        ToolResult r = tool.execute(args("{\"items\":[{\"text\":\"任务B\",\"done\":false}]}"));
        assertTrue(r.ok);
        assertFalse("TodoWrite 再次写入必须重新显示进度栏", list.isDismissed());
        assertEquals(1, list.items.size());
        assertEquals("任务B", list.items.get(0).text);
    }
}
