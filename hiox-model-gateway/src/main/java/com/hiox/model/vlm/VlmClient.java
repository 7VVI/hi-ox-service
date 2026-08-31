package com.hiox.model.vlm;

/**
 * 视觉语言模型 SPI：图 + 问题 → 描述/答案。
 * 主模型不支持视觉时的"双模型协作"路径使用（架构文档 §11）。
 */
public interface VlmClient {

    String describe(ImageInput image, String question);

    record ImageInput(String urlOrDataUrl, String mimeType) {

        public static ImageInput ofUrl(String url) {
            return new ImageInput(url, null);
        }
    }
}
