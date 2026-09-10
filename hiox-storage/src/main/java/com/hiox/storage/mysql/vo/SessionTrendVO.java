package com.hiox.storage.mysql.vo;

/**
 * 会话趋势单日数据点：sessions=当日新建会话数（chat_conversation 聚合），
 * activeSessions=当日活跃会话数（ops_stat_daily 落盘值）。
 * 两路查询各自只填充自己的分量，缺失分量为 null，由服务层补 0 —— 故用包装类型。
 */
public record SessionTrendVO(String day, Long sessions, Long activeSessions) {
}
