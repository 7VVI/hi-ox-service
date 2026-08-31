package com.hiox.agent.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 会话槽位记忆（指代消解第一层，架构文档 §6.2 / §13.1）。
 * 工具命中产品/文档并获用户确认后写入；改写步骤优先用槽位解释代词，
 * 免调用模型、零延迟，是"改写增强检索但不引入新故障点"的基础。
 */
public final class SlotMemory {

    public static final String LAST_PRODUCT_SKU = "lastProductSku";
    public static final String LAST_PRODUCT_NAME = "lastProductName";
    public static final String LAST_DOC_ID = "lastDocId";
    public static final String PENDING_TOPIC = "pendingTopic";

    private final Map<String, String> slots = new HashMap<>();

    public void put(String key, String value) {
        if (key == null || value == null || value.isBlank()) {
            return;
        }
        synchronized (slots) {
            slots.put(key, value);
        }
    }

    public Optional<String> get(String key) {
        synchronized (slots) {
            return Optional.ofNullable(slots.get(key));
        }
    }

    /** 展示名：有产品名用名字，否则 SKU。 */
    public String productNameOrSku() {
        return get(LAST_PRODUCT_NAME).orElseGet(() -> get(LAST_PRODUCT_SKU).orElse(null));
    }

    public Map<String, String> snapshot() {
        synchronized (slots) {
            return new HashMap<>(slots);
        }
    }

    public void loadFrom(Map<String, String> restored) {
        if (restored != null) {
            synchronized (slots) {
                slots.putAll(restored);
            }
        }
    }

    @Override
    public String toString() {
        return snapshot().toString();
    }
}
