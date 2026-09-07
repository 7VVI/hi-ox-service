package com.hiox.server.api.vo;

/** 模型熔断器快照 VO。 */
public record BreakerSnapshotVO(String model, String state, int samples, long failures) {
}
