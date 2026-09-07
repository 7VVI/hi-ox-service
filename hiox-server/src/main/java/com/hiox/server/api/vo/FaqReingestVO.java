package com.hiox.server.api.vo;

import java.util.Map;

/** FAQ 手动重灌结果 VO：任务状态 + 各文档入库条数。 */
public record FaqReingestVO(String status, Map<String, Integer> counts) {
}
