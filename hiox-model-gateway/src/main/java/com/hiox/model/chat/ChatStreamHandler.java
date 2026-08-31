package com.hiox.model.chat;

/**
 * 模型流回调。契约：
 * <ul>
 *   <li>onEvent 0..N 次；onComplete / onError 有且仅有一次、之后不再有其它回调</li>
 *   <li>FailoverChain 保证：只有"尚无任何事件外发"时才会静默切换成员重试，
 *       因此上层不会收到重复内容</li>
 * </ul>
 */
public interface ChatStreamHandler {

    void onEvent(ChatEvent event);

    /** 正常完成（含 Finish 事件已派发后的收尾）。 */
    default void onComplete(ModelDescriptor usedModel, Usage usage) {
    }

    /** 唯一的失败出口。ex 分类见 {@code FailureKind}。 */
    void onError(Throwable error);
}
