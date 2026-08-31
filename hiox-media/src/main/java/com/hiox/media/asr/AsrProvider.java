package com.hiox.media.asr;

/**
 * 语音识别供应商扩展点（R7）。
 * 非实时：上传 ≤60s 录音 → transcribeSync；实时 WS 链路 P1 扩展同 SPI。
 */
public interface AsrProvider extends com.hiox.common.spi.ExtensionPoint {

    String name();

    default boolean configured() {
        return true;
    }

    /**
     * @param audio   音频字节（wav/mp3/m4a/ogg 之一，由 meta 标注）
     * @param meta    格式元数据
     * @param timeout 超时预算；实现应在超时前后及时返回而不是无限阻塞
     * @return 纯文本转写结果
     * @throws Exception 识别失败（编排器会切换下一家并熔断记录）
     */
    String transcribeSync(byte[] audio, AudioMeta meta, java.time.Duration timeout) throws Exception;

    record AudioMeta(String format, int sampleRateHz, long durationMsHint) {
        public static AudioMeta wav(long ms) {
            return new AudioMeta("wav", 16000, ms);
        }
    }
}
