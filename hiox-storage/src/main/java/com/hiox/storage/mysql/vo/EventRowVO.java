package com.hiox.storage.mysql.vo;

/** 事件回放行 VO：seq + 事件类型 + 原始 JSON。 */
public record EventRowVO(long seq, String type, String payloadJson) {
}
