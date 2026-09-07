package com.hiox.server.api.vo;

import java.util.List;

/** 模型服务健康 VO：主模型 + 熔断器链 + ASR 供应商。 */
public record ModelHealthVO(String primaryModel, List<BreakerSnapshotVO> breakers,
                            java.util.List<String> asrProviders) {
}
