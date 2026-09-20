package com.hiox.agent.rollout;

import com.hiox.agent.event.SequencedEvent;
import com.hiox.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文件版 rollout：一行一个完整 JSON 信封 {seq, ts, payload}。
 * 写入即 flush（客服单条事件小，直接追加成本可接受；量级上来后再换批量缓冲）。
 */
public final class FileRolloutStore implements RolloutStore {

    private static final Logger log = LoggerFactory.getLogger(FileRolloutStore.class);

    private final Path baseDir;
    private final Object writeLock = new Object();

    public FileRolloutStore(Path baseDir) {
        this.baseDir = baseDir;
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建 rollout 目录: " + baseDir, e);
        }
    }

    private Path fileOf(String sessionId) {
        return baseDir.resolve(sanitize(sessionId) + ".jsonl");
    }

    private static String sanitize(String sessionId) {
        return sessionId.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    @Override
    public void append(String sessionId, SequencedEvent event) {
        String line = Json.toJson(event);
        synchronized (writeLock) {
            try {
                Files.writeString(fileOf(sessionId), line + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new IllegalStateException("rollout 写入失败", e);
            }
        }
    }

    @Override
    public List<SequencedEvent> replayAfter(String sessionId, long afterSeq) {
        Path f = fileOf(sessionId);
        if (!Files.exists(f)) {
            return List.of();
        }
        List<SequencedEvent> out = new ArrayList<>();
        try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    SequencedEvent e = Json.MAPPER.readValue(line, SequencedEvent.class);
                    if (e.seq() > afterSeq) {
                        out.add(e);
                    }
                } catch (Exception parseIgnore) {
                    log.warn("[rollout] 跳过损坏行: {}", line.substring(0, Math.min(80, line.length())));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("rollout 读取失败: " + f, e);
        }
        out.sort(Comparator.comparingLong(SequencedEvent::seq));
        return out;
    }

    @Override
    public long tailSeq(String sessionId) {
        Path file = fileOf(sessionId);
        if (!Files.exists(file)) return 0;
        long maximum = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    maximum = Math.max(maximum, Json.MAPPER.readValue(line, SequencedEvent.class).seq());
                } catch (Exception corrupt) {
                    log.warn("[rollout] 恢复事件序号时跳过损坏记录");
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("rollout 序号恢复失败", failure);
        }
        return maximum;
    }

    /** 仅用于避免未使用告警的说明性字段：未来按天分片时的文件名模板。 */
    static final Map<String, String> RESERVED = Map.of();
}
