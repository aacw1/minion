package com.minion.core.tools;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class SchemaGeneratorTest {

    @Test
    public void objectSchema_shape() {
        JsonObject s = SchemaGenerator.objectSchema("示例工具", new String[]{"a", "b"}, new String[]{"a"});
        assertEquals("object", s.get("type").getAsString());
        assertEquals("示例工具", s.get("description").getAsString());
        JsonObject props = s.getAsJsonObject("properties");
        assertTrue(props.has("a"));
        assertTrue(props.has("b"));
        assertEquals("string", props.get("a").getAsJsonObject().get("type").getAsString());
        assertEquals(1, s.getAsJsonArray("required").size());
        assertEquals("a", s.getAsJsonArray("required").get(0).getAsString());
    }

    /** 带属性描述的重载：{名称, 描述} 二元组；描述为空时不输出该字段 */
    @Test
    public void objectSchema_withPropertyDescriptions() {
        JsonObject s = SchemaGenerator.objectSchema("带描述", new String[][]{
                {"a", "描述A"}, {"b", null}}, new String[]{"a"});
        JsonObject props = s.getAsJsonObject("properties");
        assertEquals("string", props.getAsJsonObject("a").get("type").getAsString());
        assertEquals("描述A", props.getAsJsonObject("a").get("description").getAsString());
        assertFalse(props.getAsJsonObject("b").has("description"));
        assertEquals("a", s.getAsJsonArray("required").get(0).getAsString());
    }

    /** 链式构造器必须保留每个属性的真实类型与字段说明，而非退回全 string。 */
    @Test
    public void builder_preservesTypedPropertiesAndDescriptions() {
        JsonObject s = SchemaGenerator.builder("混合类型")
                .string("path", "路径")
                .integer("limit", "上限")
                .booleanProp("all", "全部")
                .required("path", "limit")
                .build();
        assertEquals("object", s.get("type").getAsString());
        assertEquals("混合类型", s.get("description").getAsString());
        JsonObject props = s.getAsJsonObject("properties");
        assertEquals("string", props.getAsJsonObject("path").get("type").getAsString());
        assertEquals("integer", props.getAsJsonObject("limit").get("type").getAsString());
        assertEquals("boolean", props.getAsJsonObject("all").get("type").getAsString());
        assertEquals("上限", props.getAsJsonObject("limit").get("description").getAsString());
        assertEquals(2, s.getAsJsonArray("required").size());
        assertEquals("limit", s.getAsJsonArray("required").get(1).getAsString());
    }
}
