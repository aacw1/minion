package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

public class SchemaGenerator {

    /** 工具 schema 链式构造器：每个属性显式声明类型，避免默认全 string 的契约错误。 */
    public static Builder builder(String description) { return new Builder(description); }

    public static final class Builder {
        private final JsonObject schema = new JsonObject();
        private final JsonObject properties = new JsonObject();
        private final JsonArray required = new JsonArray();

        private Builder(String description) {
            schema.addProperty("type", "object");
            schema.addProperty("description", description);
        }

        public Builder string(String name, String description) {
            return property(name, "string", description);
        }

        public Builder integer(String name, String description) {
            return property(name, "integer", description);
        }

        public Builder booleanProp(String name, String description) {
            return property(name, "boolean", description);
        }

        /** 自定义属性（数组、嵌套对象等）；调用方负责属性本身的 JSON Schema 结构。 */
        public Builder add(String name, JsonObject property) {
            properties.add(name, property);
            return this;
        }

        public Builder required(String... names) {
            for (String name : names) required.add(name);
            return this;
        }

        public JsonObject build() {
            schema.add("properties", properties);
            if (required.size() > 0) schema.add("required", required);
            return schema;
        }

        private Builder property(String name, String type, String description) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", type);
            if (description != null && !description.isEmpty()) prop.addProperty("description", description);
            properties.add(name, prop);
            return this;
        }
    }

    /** 全 string 参数的对象 schema */
    public static JsonObject objectSchema(String description, String[] properties, String[] required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", description);
        JsonObject props = new JsonObject();
        for (String p : properties) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "string");
            props.add(p, prop);
        }
        schema.add("properties", props);
        if (required.length > 0) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            schema.add("required", req);
        }
        return schema;
    }

    /** 带属性描述的对象 schema：properties 为 {名称, 描述} 二元组，描述为 null/空则不输出该字段。
     *  供需要向模型说明参数语义的工具使用（如 Glob 的 pattern 基准），旧签名行为不变。 */
    public static JsonObject objectSchema(String description, String[][] properties, String[] required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", description);
        JsonObject props = new JsonObject();
        for (String[] p : properties) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "string");
            if (p.length > 1 && p[1] != null && !p[1].isEmpty()) prop.addProperty("description", p[1]);
            props.add(p[0], prop);
        }
        schema.add("properties", props);
        if (required.length > 0) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            schema.add("required", req);
        }
        return schema;
    }
}
