package com.hiox.tools.docs;

import java.util.List;
import java.util.Optional;

/** 支持文档仓储端口（R2 文档下载白名单）。 */
public interface SupportDocRepository {

    Optional<SupportDoc> byId(String docId);

    List<SupportDoc> search(String keyword, int limit);

    record SupportDoc(String docId, String title, DocType type, String version,
                      String downloadUrl, String format, String sizeLabel) {

        public enum DocType {MANUAL, FIRMWARE, DRIVER, CASE}
    }
}
