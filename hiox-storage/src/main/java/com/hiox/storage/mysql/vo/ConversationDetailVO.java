package com.hiox.storage.mysql.vo;

import java.util.List;

/** 会话审计详情 VO：会话元信息 + 全部轮次。 */
public record ConversationDetailVO(
        String id,
        boolean unavailable,
        List<TurnRowVO> turns) {
}
