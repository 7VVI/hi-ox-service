package com.hiox.media.asr;

import com.hiox.common.HioxException;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;

/**
 * ASR 编排器：按 priority 依次尝试已配置的供应商。
 * 单家失败尝试下一家；全部失败抛出业务异常由上层引导"改用键盘输入"——
 * 语音链路故障绝不拖垮对话主链路。
 */
public final class AsrDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AsrDispatcher.class);

    public record Result(String text, String providerName) {
    }

    private final List<AsrProvider> providers;

    public AsrDispatcher(List<AsrProvider> providers) {
        this.providers = providers.stream()
                .sorted(java.util.Comparator.comparingInt(p -> p.getClass()
                        .getAnnotation(Capability.class) == null ? 100
                        : p.getClass().getAnnotation(Capability.class).priority()))
                .toList();
    }

    public List<String> availableProviders() {
        return providers.stream().filter(AsrProvider::configured).map(AsrProvider::name).toList();
    }

    public Result transcribe(byte[] audio, AsrProvider.AudioMeta meta, Duration totalBudget) {
        long deadline = System.nanoTime() + totalBudget.toNanos();
        for (AsrProvider p : providers) {
            if (!p.configured()) {
                continue;
            }
            long remainMs = java.util.concurrent.TimeUnit.NANOSECONDS
                    .toMillis(deadline - System.nanoTime());
            if (remainMs <= 0) {
                break;
            }
            try {
                String text = p.transcribeSync(audio, meta, Duration.ofMillis(Math.min(remainMs, 8000)));
                if (text != null && !text.isBlank()) {
                    return new Result(text.trim(), p.name());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("[asr] provider '{}' failed: {}", p.name(), e.toString());
            }
        }
        throw new HioxExceptionWrap("所有语音识别服务暂不可用");
    }

    static final class HioxExceptionWrap extends RuntimeException {
        HioxExceptionWrap(String msg) {
            super(msg);
        }
    }
}
