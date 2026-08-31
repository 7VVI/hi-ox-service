package com.hiox.media.asr;

import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * 回显 ASR（开发演示）：无需任何密钥即可跑通语音链路。
 * 生产部署时按 priority 配置讯飞/阿里供应商后自动让位。
 */
@Capability(value = AsrProvider.class, priority = 900)
public final class EchoMockAsrProvider implements AsrProvider {

    private static final Logger log = LoggerFactory.getLogger(EchoMockAsrProvider.class);

    @Override
    public String name() {
        return "echo-mock";
    }

    @Override
    public String transcribeSync(byte[] audio, AudioMeta meta, Duration timeout) {
        // 演示话术：真实供应商上线后由其返回实际转写
        log.info("[asr:echo] mock transcribe {} bytes, fmt={}", audio.length, meta.format());
        return "HT-2000 的续航时间是多少";
    }
}
