package com.hiox.server.service;

import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.common.Ids;
import com.hiox.storage.oss.MinioObjectStorage;
import com.hiox.storage.oss.ObjectStorage;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 资产服务（图片/语音/文件的统一入口）。
 * 字节全部经 {@link ObjectStorage}：local 模式落磁盘目录，minio 模式进私有桶。
 * 元数据索引仅记录 contentType/kind 等展示字段（云端资产的字节真源在桶里）。
 */
@Service
public class AssetStore {

    public record AssetInfo(String assetId, String kind /*image|audio|file*/,
                            String contentType, long bytes) {
    }

    public record Entry(String ossKey, String contentType, long size, String kind) {
    }

    private final ObjectStorage storage;
    private final Map<String, Entry> index = new ConcurrentHashMap<>();

    public AssetStore(ObjectStorage storage) {
        this.storage = storage;
    }

    private static String extOf(String filenameOrContentType) {
        String n = filenameOrContentType == null ? "" : filenameOrContentType.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "jpg";
        if (n.endsWith(".png")) return "png";
        if (n.endsWith(".webp")) return "webp";
        if (n.endsWith(".wav")) return "wav";
        if (n.endsWith(".m4a")) return "m4a";
        if (n.endsWith(".ogg")) return "ogg";
        if (n.endsWith(".mp3")) return "mp3";
        if (n.contains("jpeg") || n.contains("jpg")) return "jpg";
        if (n.contains("png")) return "png";
        if (n.contains("webp")) return "webp";
        if (n.contains("wav")) return "wav";
        if (n.contains("ogg")) return "ogg";
        if (n.contains("mp3")) return "mp3";
        if (n.contains("mp4")) return "m4a";
        return "bin";
    }

    public AssetInfo save(MultipartFile file) {
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new HioxException(ErrorCode.UNSUPPORTED_ASSET, "读取上传内容失败");
        }
        Sniff sniff = Sniff.detect(bytes, file.getOriginalFilename());
        if (!sniff.allowed()) {
            throw new HioxException(ErrorCode.UNSUPPORTED_ASSET,
                    "仅支持 jpg/png/webp 图片或 mp3/wav/m4a/ogg 音频");
        }
        if ("image".equals(sniff.kind()) && bytes.length > 10 * 1024 * 1024) {
            throw new HioxException(ErrorCode.INVALID_ARGUMENT, "图片不能超过 10MB");
        }
        String id = Ids.id("a");
        String key = "assets/" + id + "." + sniff.ext();
        try {
            storage.put(key, bytes, sniff.contentType());
        } catch (RuntimeException e) {
            throw new HioxException(ErrorCode.INTERNAL_ERROR, "资产存储失败: " + e.getMessage());
        }
        index.put(id, new Entry(key, sniff.contentType(), bytes.length, sniff.kind()));
        return new AssetInfo(id, sniff.kind(), sniff.contentType(), bytes.length);
    }

    /** 会话侧音频读取等内部用途。 */
    public byte[] readBytes(String assetId) {
        Entry e = meta(assetId);
        return storage.get(e.ossKey());
    }

    /** 对外回源 URL：local=站内路径；minio=限时签名链接。 */
    public String publicUrl(String assetId) {
        Entry e = meta(assetId);
        if (storage.kind() == ObjectStorage.Kind.MINIO) {
            return ((MinioObjectStorage) storage).presignedGet(
                    e.ossKey(), java.time.Duration.ofSeconds(900));
        }
        return "/api/v1/assets/" + assetId;
    }

    // ---- 以下保留给 AssetController / ConversationService 的兼容面 ----

    private Entry meta(String assetId) {
        Entry e = index.get(assetId);
        if (e == null) {
            throw HioxException.of(ErrorCode.ASSET_NOT_FOUND, "%s", assetId);
        }
        return e;
    }

    public record LoadedEntry(String ossKey, byte[] data, String contentType, long size,
                              String kind, java.nio.file.Path localPath /*仅本地实现非空*/) {
    }

    public LoadedEntry loadEntry(String assetId) {
        Entry e = meta(assetId);
        java.nio.file.Path p = storage.toLocalPath(e.ossKey());
        byte[] data = storage.get(e.ossKey());
        return new LoadedEntry(e.ossKey(), data, e.contentType(), e.size(), e.kind(), p);
    }

    /** @deprecated 兼容旧调用；新代码使用 loadEntry/readBytes */
    @Deprecated
    public LegacyEntry load(String assetId) {
        Entry e = index.get(assetId);
        if (e == null) {
            throw HioxException.of(ErrorCode.ASSET_NOT_FOUND, "%s", assetId);
        }
        return new LegacyEntry(e.contentType());
    }

    public record LegacyEntry(String contentType) {
    }

    /**
     * 二进制魔数嗅探（扩展名仅作补充提示）。
     */
    record Sniff(boolean allowed, String kind, String ext, String contentType) {

        static Sniff detect(byte[] b, String name) {
            if (b.length < 12) return NONE;
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8)
                return new Sniff(true, "image", "jpg", "image/jpeg");
            if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G')
                return new Sniff(true, "image", "png", "image/png");
            if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W')
                return new Sniff(true, "audio", "wav", "audio/wav");
            if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p')
                return new Sniff(true, "audio", "m4a", "audio/mp4");
            if (b[0] == 'O' && b[1] == 'g' && b[2] == 'g')
                return new Sniff(true, "audio", "ogg", "audio/ogg");
            if (((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFB) || (b[0] == 'I' && b[1] == 'D' && b[2] == '3'))
                return new Sniff(true, "audio", "mp3", "audio/mpeg");
            return NONE;
        }

        private static final Sniff NONE = new Sniff(false, "", "", "");
    }
}
