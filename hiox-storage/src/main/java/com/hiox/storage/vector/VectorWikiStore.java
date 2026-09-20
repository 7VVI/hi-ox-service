package com.hiox.storage.vector;

import java.util.List;

/**
 * Wiki 百科页向量镜像 SPI（MySQL kb_wiki_page 是文本事实源，本存储可随时重建）。
 */
public interface VectorWikiStore {

    /** host/连接与默认嵌入服务均已配置才可用。 */
    boolean available();

    /** 单页镜像：按 pageId 删旧 → 向量化写入（best-effort，失败仅告警）。 */
    void replacePage(long pageId, String libraryId, String docId,
                     String title, String pageType, String content);

    /** 整库重嵌（重建/批量生成后调用；实现可 best-effort）。 */
    void replaceLibrary(String libraryId, List<WikiRow> pages);

    /** 按页面删除镜像；失败仅告警。 */
    void removeByPage(long pageId);

    /** 按库删除镜像；失败仅告警。 */
    void removeByLibrary(String libraryId);

    /** 库范围语义检索；score 为 0~1 归一相似度，失败返回空列表。 */
    List<WikiHit> search(String query, List<String> libraryIds, int topK, long budgetMs);

    /** 向量镜像行（服务层组装后写入）。 */
    record WikiRow(long pageId, String libraryId, String docId, String title,
                   String pageType, String content) {
    }

    /** Wiki 命中：页面元信息 + 正文 + 0~1 归一相似度。 */
    record WikiHit(long pageId, String libraryId, String docId, String title,
                   String pageType, String content, float score) {
    }
}
