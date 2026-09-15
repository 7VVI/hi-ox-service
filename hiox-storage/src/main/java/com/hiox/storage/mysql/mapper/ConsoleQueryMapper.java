package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hiox.storage.mysql.vo.ConversationDetailVO;
import com.hiox.storage.mysql.vo.ConversationRowVO;
import com.hiox.storage.mysql.vo.FeedbackCountVO;
import com.hiox.storage.mysql.vo.FeedbackRowVO;
import com.hiox.storage.mysql.vo.FeedbackTrendVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import com.hiox.storage.mysql.vo.SessionTrendVO;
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

    /** 会话分页：query 模糊匹配 ID/标题/用户；startDate/endDate 限定创建时间范围（YYYY-MM-DD，空串不限）；最近活跃在前。分页由 MyBatis-Plus 分页插件物理执行（自动 count + LIMIT）。 */
    IPage<ConversationRowVO> selectConversationPage(IPage<ConversationRowVO> page,
                                                    @Param("query") String query,
                                                    @Param("startDate") String startDate,
                                                    @Param("endDate") String endDate);

    /** 会话总数（筛选条件同 selectConversationPage，供分页计算）。 */
    long countConversations(@Param("query") String query,
                            @Param("startDate") String startDate,
                            @Param("endDate") String endDate);

    /** 会话全部轮次（旧→新，审计阅读顺序）。 */
    List<TurnRowVO> selectTurnsAsc(@Param("id") String id);

    /** 删除会话主记录（历史轮次由 ConversationMapper/ConversationHistoryMapper 级联清理）。 */
    int deleteConversation(@Param("id") String id);

    // ------------------------------------------------------------- 反馈效果

    /** 反馈分页：query 模糊匹配会话 ID/标题；rating=good|bad 过滤；日期范围限定创建时间（空串不限）。分页由 MyBatis-Plus 分页插件物理执行。 */
    IPage<FeedbackRowVO> selectFeedbackPage(IPage<FeedbackRowVO> page,
                                            @Param("query") String query,
                                            @Param("rating") String rating,
                                            @Param("startDate") String startDate,
                                            @Param("endDate") String endDate);

    /** 反馈全量计数（总数/好评/差评，供指标卡）。 */
    FeedbackCountVO selectFeedbackCount();

    /** 近 days 天按日好评/差评计数（趋势图；无反馈的日期缺行，由服务层补零）。 */
    List<FeedbackTrendVO> selectFeedbackTrend(@Param("days") int days);

    // ------------------------------------------------------------- 会话趋势统计

    /** 近 days 天按日新建会话数（按创建日聚合；无会话的日期缺行，由服务层补零）。 */
    List<SessionTrendVO> selectSessionCreatedTrend(@Param("days") int days);

    /** 近 days 天按日活跃会话数（Redis 定时落盘的 ops_stat_daily 历史）。 */
    List<SessionTrendVO> selectDailyActiveStats(@Param("days") int days);

    /** 活跃会话落盘 upsert（同日覆盖写；Redis 键存在才调用，不会清零已有统计）。 */
    int upsertDailyActiveStat(@Param("day") String day, @Param("activeCount") int activeCount);

    // ------------------------------------------------------------- 知识库后台

    /** 全部文档清单（含归档元数据与异步摄取任务态），最近摄取在前。 */
    List<KbDocVO> selectKbDocuments();

    /** 单文档归档元数据（后台预览回源用）；不存在返回 null。 */
    KbDocVO selectKbArchiveMeta(@Param("docId") String docId);

    // ------------------------------------------------------------- 知识库实体

    /** 知识库新建/设置（同 libraryId 幂等覆盖）；enabled=1/0 控制库级启停；graph/wiki 开关与本体 JSON 随存。 */
    int upsertLibrary(@Param("libraryId") String libraryId, @Param("name") String name,
                      @Param("description") String description, @Param("embedModel") String embedModel,
                      @Param("sliceMode") String sliceMode, @Param("sliceConfig") String sliceConfig,
                      @Param("enabled") int enabled, @Param("graphEnabled") int graphEnabled,
                      @Param("wikiEnabled") int wikiEnabled, @Param("ontology") String ontology);

    /** 知识库列表（附文档数/分块数汇总），按创建时间倒序。 */
    List<KbLibraryVO> selectLibraries();

    /** 按 ID 查单个知识库（附文档数/分块数汇总）；不存在返回 null。 */
    KbLibraryVO selectLibrary(@Param("libraryId") String libraryId);

    /** 删除知识库记录（仅删 kb_library 行，文档解挂保留）。 */
    int deleteLibrary(@Param("libraryId") String libraryId);

    /** 某知识库下的文档清单（含文档级切片策略与摄取任务态）。 */
    List<KbDocVO> selectLibraryDocuments(@Param("libraryId") String libraryId);

    /** 文档挂载到知识库 + 记录文档级切片策略覆盖。 */
    int attachDocument(@Param("docId") String docId, @Param("libraryId") String libraryId,
                       @Param("sliceMode") String sliceMode, @Param("sliceConfig") String sliceConfig);

    /** 已启用且图谱开关打开的库 ID（图谱检索器过滤范围）。 */
    List<String> selectGraphEnabledLibraries();

    /** 已启用且 Wiki 开关打开的库 ID（Wiki 检索器过滤范围）。 */
    List<String> selectWikiEnabledLibraries();
}
