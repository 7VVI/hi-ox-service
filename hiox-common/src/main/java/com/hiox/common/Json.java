package com.hiox.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.util.function.Supplier;

/**
 * 全局共享 ObjectMapper 配置。各模块禁止自建 mapper，
 * 保证事件协议 / rollout 序列化格式唯一。
 */
public final class Json {

    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(SerializationFeature.WRITE_ENUMS_USING_TO_STRING);

    private Json() {
    }

    public static String toJson(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化失败: " + o.getClass(), e);
        }
    }

    /** 日志/观测场景使用：序列化失败返回占位串而不抛异常。 */
    public static String toJsonSafe(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            return "{\"_serialize_error\":true}";
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new HioxException(ErrorCode.INTERNAL_ERROR, "反序列化失败: " + e.getMessage());
        }
    }

    public static <T> T fromJsonOrDefault(String json, Class<T> type, Supplier<T> fallback) {
        try {
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            return fallback.get();
        }
    }

    public static JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw HioxException.of(ErrorCode.INVALID_ARGUMENT, "JSON 解析失败: %s", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> T convert(Object source, Class<T> type) {
        return MAPPER.convertValue(source, type);
    }
}
