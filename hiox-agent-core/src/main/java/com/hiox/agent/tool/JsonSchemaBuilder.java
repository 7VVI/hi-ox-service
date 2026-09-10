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

    /**
     * 类型校验：按 schema 的 properties.type 检查已提供参数的取值类型
     * （保证"工具永远不会收到类型错误的参数"——类型不符在执行前拦截）。
     *
     * @return 不符清单，形如 "query 期望 number，实际 string"；空 = 全部通过
     */
    public static java.util.List<String> typeMismatches(JsonNode args, JsonNode schema) {
        var bad = new java.util.ArrayList<String>();
        JsonNode props = schema.path("properties");
        if (!props.isObject()) {
            return bad;
        }
        props.fieldNames().forEachRemaining(name -> {
            String expected = props.path(name).path("type").asText("");
            if (expected.isEmpty()) {
                return;
            }
            JsonNode v = args.path(name);
            if (v.isMissingNode() || v.isNull()) {
                return; // 缺失由 required 管，类型只校验已提供的
            }
            if (!matchesType(v, expected)) {
                bad.add(name + " 期望 " + expected + "，实际 " + actualType(v));
            }
        });
        return bad;
    }

    private static boolean matchesType(JsonNode v, String expected) {
        return switch (expected) {
            case "string" -> v.isTextual();
            case "number" -> v.isNumber();
            case "integer" -> v.isIntegralNumber();
            case "boolean" -> v.isBoolean();
            case "object" -> v.isObject();
            case "array" -> v.isArray();
            default -> true; // 未声明的类型约束不拦截
        };
    }

    private static String actualType(JsonNode v) {
        if (v.isTextual()) return "string";
        if (v.isIntegralNumber()) return "integer";
        if (v.isNumber()) return "number";
        if (v.isBoolean()) return "boolean";
        if (v.isObject()) return "object";
        if (v.isArray()) return "array";
        if (v.isNull()) return "null";
        return "unknown";
    }
}
