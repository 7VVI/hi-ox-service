package com.hiox.server.service.stats;

import java.time.LocalDate;

/**
 * 活跃会话统计接口：Redis 按日集合实时计数 + 定时落盘 MySQL（ops_stat_daily）。
 *
 * <p>打点：用户发消息时 SADD 会话 ID 到按日集合，当日去重；
 * 落盘：定时任务对今天/昨天两个键 SCARD 后 upsert 进 MySQL（昨天兜底跨零点尾部数据）；
 * 读取：趋势接口用「DB 落盘历史 ∪ Redis 实时值」取大，Redis 丢失/未启用时仍有落盘历史。
 * 任一依赖不可用只静默降级（告警限频），绝不阻塞聊天主链路。</p>
 */
public interface ActiveSessionStatsService {

    /** 会话产生互动（用户发消息）时打点：异步 SADD，重复成员自然去重；失败静默。 */
    void record(String conversationId);

    /** 定时落盘：今天 + 昨天（跨零点兜底）；键不存在（过期/未启用/Redis 清空）则跳过，不清零历史。 */
    void flushToDatabase();

    /** 某日实时活跃数（趋势合并用）；Redis 不可用/未启用返回 0，由服务层与落盘历史取大。 */
    long liveActiveCount(LocalDate day);
}
