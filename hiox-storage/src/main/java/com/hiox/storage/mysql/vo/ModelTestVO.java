package com.hiox.storage.mysql.vo;

/**
 * 模型连通性测试结果：真实发起一次最小请求（对话模型=一轮极短生成；向量模型=一次短文本向量化）。
 * ok=false 时 message 为可读失败原因（鉴权/端点/超时等），latencyMs 为失败前耗时。
 */
public record ModelTestVO(boolean ok, long latencyMs, String model, String message) {
}
