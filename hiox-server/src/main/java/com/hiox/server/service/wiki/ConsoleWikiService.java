package com.hiox.server.service.wiki;

import com.hiox.server.api.vo.WikiPageDetailVO;
import com.hiox.server.api.vo.WikiPageListVO;
import com.hiox.server.api.vo.WikiRebuildVO;
import com.hiox.server.api.vo.WikiUpdateReqVO;

/**
 * Wiki 后台服务接口：页面列表/阅读/手工编辑/删除、重建入队、互链刷新。
 * 反链在读取时按全库出链 JSON 现算（页面量小，无需冗余存储）。
 */
public interface ConsoleWikiService {

    /** 页面列表（type/pageType 过滤 + query 模糊匹配 + 反链计数 + 出链标题解析）。 */
    WikiPageListVO pages(String libraryId, String type, String query);

    /** 页面详情：正文 + 溯源 + 反链（哪些页面链接进来）。 */
    WikiPageDetailVO page(String libraryId, long pageId);

    /** 手工编辑：标题/正文/别名更新 → 重算互链 → 向量镜像刷新；返回更新后的详情。 */
    WikiPageDetailVO updatePage(String libraryId, long pageId, WikiUpdateReqVO req);

    /** 删除页面（MySQL + 向量镜像）。 */
    void deletePage(String libraryId, long pageId);

    /** 重建 Wiki（docId 空 = 库内全部 READY 文档重新入队）。 */
    WikiRebuildVO rebuild(String libraryId, String docId);

    /** 手动刷新库级索引与互链（不重新生成页面），返回刷新后的页面列表。 */
    WikiPageListVO refreshLinks(String libraryId);
}
