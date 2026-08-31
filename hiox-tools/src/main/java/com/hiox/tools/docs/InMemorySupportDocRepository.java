package com.hiox.tools.docs;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 内存文档库（演示种子）。 */
public final class InMemorySupportDocRepository implements SupportDocRepository {

    private final Map<String, SupportDoc> docs = new ConcurrentHashMap<>();

    public InMemorySupportDocRepository seedDefaults() {
        put(new SupportDoc("D55", "HT-2000 操作手册 v3.2", SupportDoc.DocType.MANUAL,
                "v3.2", "/files/d55-ht2000-manual.txt", "TXT", "18KB"));
        put(new SupportDoc("D56", "R90 固件升级说明 v1.4", SupportDoc.DocType.FIRMWARE,
                "v1.4", "/files/d56-r90-firmware.txt", "TXT", "9KB"));
        put(new SupportDoc("D60", "CORS 账号申请流程", SupportDoc.DocType.CASE,
                "v2.0", "/files/d60-cors-flow.txt", "TXT", "6KB"));
        return this;
    }

    public void put(SupportDoc d) {
        docs.put(d.docId(), d);
    }

    @Override
    public Optional<SupportDoc> byId(String docId) {
        return Optional.ofNullable(docs.get(docId));
    }

    @Override
    public List<SupportDoc> search(String keyword, int limit) {
        String k = keyword == null ? "" : keyword.trim();
        var out = new java.util.ArrayList<SupportDoc>();
        for (var d : docs.values()) {
            if (k.isEmpty() || d.title().contains(k)) {
                out.add(d);
            }
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }
}
