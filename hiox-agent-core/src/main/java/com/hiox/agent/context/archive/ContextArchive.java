package com.hiox.agent.context.archive;

import com.hiox.model.chat.AgentMessage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 原文归档独立于可裁剪工作上下文；调用方必须先 append，再推进 checkpoint。 */
public interface ContextArchive {
    /** 单轮不可变原文，包含工具调用/结果等完整消息；序号在会话内不可复用。 */
    record Turn(long turnSeq, String user, String assistant, List<AgentMessage> messages) {
        public Turn {
            if (turnSeq < 0) throw new IllegalArgumentException("Negative turn sequence");
            messages = Objects.requireNonNull(messages, "messages").stream().map(message ->
                    new AgentMessage(message.role(), message.text(),
                            message.imageUrls() == null ? null : List.copyOf(message.imageUrls()),
                            message.toolUses() == null ? null : List.copyOf(message.toolUses()),
                            message.toolCallId())).toList();
        }
    }

    /** 校验和不是签名；仅用于检测持久化损坏，sourceDigest 的原文计算由调用方负责。 */
    record Checkpoint(long version, long coveredThroughTurnSeq, String summary,
                      String sourceDigest, String checksum) {
        public static Checkpoint create(long version, long coveredThroughTurnSeq,
                                        String summary, String sourceDigest) {
            if (version <= 0 || coveredThroughTurnSeq < 0 || summary == null
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(summary)
                    || !ArchiveSupport.hex(sourceDigest)) {
                throw new IllegalArgumentException("Invalid checkpoint fields");
            }
            return new Checkpoint(version, coveredThroughTurnSeq, summary, sourceDigest,
                    checksum(version, coveredThroughTurnSeq, summary, sourceDigest));
        }

        /** 不信任反序列化字段：构造器可接受损坏数据，由此方法统一拒绝。 */
        public boolean valid() {
            return version > 0 && coveredThroughTurnSeq >= 0 && summary != null
                    && StandardCharsets.UTF_8.newEncoder().canEncode(summary)
                    && ArchiveSupport.hex(sourceDigest) && ArchiveSupport.hex(checksum)
                    && checksum.equals(checksum(version, coveredThroughTurnSeq, summary, sourceDigest));
        }

        private static String checksum(long version, long coverage, String summary, String sourceDigest) {
            // 固定域/格式版本 + big-endian long + UTF-8 字节长度前缀，不依赖 JSON 顺序或分隔符转义。
            MessageDigest digest = ArchiveSupport.sha256();
            digest.update("hiox-context-checkpoint-v1".getBytes(StandardCharsets.US_ASCII));
            digest.update(ByteBuffer.allocate(16).putLong(version).putLong(coverage).array());
            for (String field : List.of(sourceDigest, summary)) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    void append(String sessionId, Turn turn);

    /** 仅返回本会话 active 原文，after 排他；limit 必须为 1..50。 */
    List<Turn> read(String sessionId, long afterTurnSeq, int limit);

    /** 最多检查最新三份 checkpoint；无有效副本时返回 empty，存储故障不得伪装成功。 */
    Optional<Checkpoint> latest(String sessionId);

    /**
     * CAS + coverage 严格前进，coverage 必须是存在且 active 的轮次边界（不必是全部历史末轮）。
     * 无 checkpoint 时版本为 0；若最高持久版本损坏则抛 IllegalStateException，须人工修复后续写，
     * 不能用回退版本覆盖坏高版本，也不能让调用方陷入永远失败的 CAS 重试。
     */
    boolean commit(String sessionId, long expectedVersion, Checkpoint next);

    /** 仅标记 inactive；缺失轮次为 no-op，重复 append 也不会重新激活。 */
    void supersede(String sessionId, long turnSeq);
}

final class ArchiveSupport {
    private ArchiveSupport() { }

    static String session(String sessionId) {
        if (sessionId == null || sessionId.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(sessionId)) {
            throw new IllegalArgumentException("Invalid session id");
        }
        return sessionId;
    }

    static void limit(int limit) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be 1..50");
    }

    static boolean advances(long expected, ContextArchive.Checkpoint previous, ContextArchive.Checkpoint next) {
        if (previous != null && !previous.valid()) throw new IllegalStateException("Corrupt archive head; repair required");
        return expected >= 0 && expected < Long.MAX_VALUE && next != null && next.valid()
                && expected == (previous == null ? 0 : previous.version())
                && next.version() == expected + 1
                && next.coveredThroughTurnSeq() > (previous == null ? -1 : previous.coveredThroughTurnSeq());
    }

    static boolean hex(String value) {
        return value != null && value.matches("[0-9a-fA-F]{64}");
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
