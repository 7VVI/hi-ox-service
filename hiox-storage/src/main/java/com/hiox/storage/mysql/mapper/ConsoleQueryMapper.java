package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.vo.ConversationDetailVO;
import com.hiox.storage.mysql.vo.ConversationRowVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import com.hiox.storage.mysql.vo.TurnRowVO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 运营后台控制台查询 Mapper：会话审计 / 知识库后台的只读与配置查询。
 * SQL 全部在 resources/mapper/ConsoleQueryMapper.xml 维护（列别名 = VO 分量），
 * 接口只保留方法签名。与回合热路径 Mapper 隔离，避免后台大查询挤占在线 SQL。
 */
public interface ConsoleQueryMapper {

    // ------------------------------------------------------------- 对话审计

    List<ConversationRowVO> selectConversationPage(@Param("query") String query,
                                                   @Param("startDate") String startDate,
                                                   @Param("endDate") String endDate,
                                                   @Param("limit") int limit,
                                                   @Param("offset") long offset);

    long countConversations(@Param("query") String query,
                            @Param("startDate") String startDate,
                            @Param("endDate") String endDate);

    List<TurnRowVO> selectTurnsAsc(@Param("id") String id);

    int deleteConversation(@Param("id") String id);

    // ------------------------------------------------------------- 知识库后台

    List<KbDocVO> selectKbDocuments();

    KbDocVO selectKbArchiveMeta(@Param("docId") String docId);

    // ------------------------------------------------------------- 知识库实体

    int upsertLibrary(@Param("libraryId") String libraryId, @Param("name") String name,
                      @Param("description") String description, @Param("embedModel") String embedModel,
                      @Param("sliceMode") String sliceMode, @Param("sliceConfig") String sliceConfig);

    List<KbLibraryVO> selectLibraries();

    KbLibraryVO selectLibrary(@Param("libraryId") String libraryId);

    int deleteLibrary(@Param("libraryId") String libraryId);

    List<KbDocVO> selectLibraryDocuments(@Param("libraryId") String libraryId);

    int attachDocument(@Param("docId") String docId, @Param("libraryId") String libraryId,
                       @Param("sliceMode") String sliceMode, @Param("sliceConfig") String sliceConfig);
}
