package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbWikiPageEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * kb_wiki_page Mapper：Wiki 百科页持久化。
 * 同库 slug 唯一；生成链路 upsert（同 slug 覆盖正文并 version+1），手工编辑走 update。
 */
public interface KbWikiPageMapper {

    /** 生成链路 upsert：同 (library_id, slug) 覆盖正文/别名/溯源并 version+1；新行由服务层发号。 */
    int upsertPage(KbWikiPageEntity page);

    /** 手工编辑：标题/正文/别名更新。 */
    int updatePage(@Param("pageId") Long pageId, @Param("title") String title,
                   @Param("content") String content, @Param("aliases") String aliases,
                   @Param("links") String links);

    /** 只回填出链（linkify 第二遍计算反链时用）。 */
    int updateLinks(@Param("pageId") Long pageId, @Param("links") String links);

    List<KbWikiPageEntity> selectByLibrary(@Param("libraryId") String libraryId);

    KbWikiPageEntity selectById(@Param("pageId") Long pageId);

    KbWikiPageEntity selectBySlug(@Param("libraryId") String libraryId, @Param("slug") String slug);

    int deleteById(@Param("pageId") Long pageId);

    /** 删除某文档派生的全部页面（文档删除/重建前清理）。 */
    int deleteByDoc(@Param("libraryId") String libraryId, @Param("docId") String docId);

    int deleteByLibrary(@Param("libraryId") String libraryId);
}
