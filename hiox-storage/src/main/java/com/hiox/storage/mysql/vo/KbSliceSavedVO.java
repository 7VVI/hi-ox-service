package com.hiox.storage.mysql.vo;

/** 切片策略保存结果 VO：返回实际生效模式（AUTO 会解析为库默认）。 */
public record KbSliceSavedVO(String effectiveMode) {
}
