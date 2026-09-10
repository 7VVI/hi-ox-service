package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.ConsoleOverviewVO;
import com.hiox.storage.mysql.vo.SessionTrendVO;

import java.util.List;

/** 控制台概览服务。 */
public interface ConsoleOverviewService {

    /** 会话/FAQ/知识库规模汇总（依赖不可用时字段为 -1/false，不抛错）。 */
    ConsoleOverviewVO overview();

    /**
     * 近 days 天会话趋势（含当日）：sessions=按创建日聚合的新建会话数；
     * activeSessions=当日有互动的去重会话数（Redis 实时值与 MySQL 落盘历史取大）。
     * 缺失日期补零，天然连续。
     */
    List<SessionTrendVO> sessionTrend(int days);
}
