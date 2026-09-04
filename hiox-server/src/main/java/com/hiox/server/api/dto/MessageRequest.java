package com.hiox.server.api.dto;

import jakarta.validation.constraints.NotBlank;

/** 对话接口入参。 */
public record MessageRequest(
        Kind kind,
        String text,
        /** kind=AUDIO 时必填：上传返回的音频 assetId */
        String audioAssetId,
        /** kind=IMAGE 时可填：图片 assetId 列表 */
        java.util.List<String> imageAssetIds,
        String clarifyOptionId,
        /** 重新生成标记：为 true 时引擎先丢弃最后一轮问答，旧回答不进入上下文 */
        boolean regenerate,
        @NotBlank String clientMsgId) {

    public enum Kind {TEXT, IMAGE, AUDIO, CLARIFY_ANSWER}
}
