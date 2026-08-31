package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 极简 JSON Schema 构建器：让工具声明保持可读。
 * 仅覆盖客服域用得到的子集（object/string/number/boolean/array、required、enum）。
 */
public final class JsonSchemaBuilder {

    private JsonSchemaBuilder() {
    }

    public static ObjectNode object() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("type", "object");
        return root;
    }

    public static ObjectNode property(ObjectNode schema, String name, String type, String description) {
        ObjectNode props = (ObjectNode) schema.withObjectProperty("properties");
        ObjectNode p = props.putObject(name);
        p.put("type", type);
        if (description != null && !description.isBlank()) {
            p.put("description", description);
        }
        return schema;
    }

    public static ObjectNode stringEnum(ObjectNode schema, String name, String description, String... values) {
        ObjectNode props = (ObjectNode) schema.withObjectProperty("properties");
        ObjectNode p = props.putObject(name);
        p.put("type", "string");
        if (description != null) {
            p.put("description", description);
        }
        ArrayNode en = p.putArray("enum");
        for (String v : values) {
            en.add(v);
        }
        return schema;
    }

    public static ObjectNode required(ObjectNode schema, String... names) {
        ArrayNode req = schema.putArray("required");
        for (String n : names) {
            req.add(n);
        }
        return schema;
    }

    /** 粗校验：必填字段存在且非空文本。返回缺失清单。 */
    public static java.util.List<String> missingRequired(JsonNode args, JsonNode schema) {
        var missing = new java.util.ArrayList<String>();
        JsonNode req = schema.path("required");
        if (!req.isArray()) {
            return missing;
        }
        for (JsonNode r : req) {
            String field = r.asText();
            JsonNode v = args.path(field);
            if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) {
                missing.add(field);
            }
        }
        return missing;
    }
}
