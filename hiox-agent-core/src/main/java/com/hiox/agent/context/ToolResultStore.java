package com.hiox.agent.context;

import java.util.Optional;

/** 会话隔离的工具结果外置端口；引用是内容 SHA-256，不是文件路径。 */
public interface ToolResultStore {

    /** id 为 UTF-8 内容的 SHA-256 小写十六进制，totalChars 以 UTF-16 计数。 */
    record Reference(String id, int totalChars) {}

    /** 分页偏移及全文长度均以 UTF-16 字符计数，与 Java String 一致。 */
    record Slice(String content, int offset, int totalChars) {}

    /** 失败返回 empty；同会话同内容幂等，不刷新创建时间。 */
    Optional<Reference> put(String sessionId, String content);

    /** offset 允许等于全文长度；limit 必须为正且实际最多读取 4096 个字符。读取不续期。 */
    Optional<Slice> read(String sessionId, String id, int offset, int limit);

    /** 供服务定时调用；实现不得将维护故障传播到聊天主链路。 */
    default void cleanup() {}
}
