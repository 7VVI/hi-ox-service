package com.hiox.model.chat.sse;

import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;

import java.util.List;

/**
 * 协议 SSE → 统一 ChatEvent 的翻译器（每协议一个实现，纯状态机不做 IO）。
 * 抽象自 OpenAiStreamAggregator 的公共形状，供 AbstractSseChatClient 模板调用：
 * 跨 TCP chunk 半行缓冲、增量透传、工具调用分片聚合、终止判定都封装在实现内部。
 */
public interface SseTranslator {

    /** 喂入一段原始字节解码后的文本，返回此段新产生的完整事件。 */
    List<ChatEvent> feed(String rawChunk);

    /**
     * 流结束。协议完整（收到终止帧）时 trailingEvents 末尾必含 Finish；
     * clean=false 表示流被异常截断。
     */
    End endOfStream();

    /** 是否已产出过任何内容（决定错误归类为 IDLE_TIMEOUT 还是 CONNECT）。 */
    boolean sawAnyOutput();

    /** 把实现抛出的协议异常翻译为 ProviderFailure；返回 null 走通用归类。 */
    default ProviderFailure mapError(Exception e) {
        return null;
    }

    record End(boolean clean, List<ChatEvent> trailingEvents, Usage usage) {
    }
}
