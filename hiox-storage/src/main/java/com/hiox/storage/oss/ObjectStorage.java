package com.hiox.storage.oss;

/**
 * 对象存储端口（架构文档 §4：MinIO/OSS 云部署形态）。
 * 三件事：上传、读取、对外可访问 URL。
 *
 * 实现矩阵：
 *  - local  : LocalFsObjectStorage（开发默认，文件落 uploads 目录，经 /api/v1/assets 暴露）
 *  - minio  : MinioObjectStorage   （S3 兼容：MinIO/阿里OSS/腾讯COS 兼容模式）
 */
public interface ObjectStorage {

    /** @return 落盘后的对象键（可能与入参一致） */
    String put(String key, byte[] data, String contentType);

    byte[] get(String key);

    boolean exists(String key);

    /**
     * 对外可读 URL：
     * - local 返回站内相对路径（由 AssetController 回源）；
     * - minio 默认私有桶 → 返回限时预签名 URL（架构 §12 防外链）。
     */
    String publicUrl(String key);

    /** 仅本地实现返回真实文件路径（流式回源优化）；云端实现返回 null。 */
    default java.nio.file.Path toLocalPath(String key) { return null; }

    /** 实现标识，供上层分派回源策略。 */
    Kind kind();

    enum Kind {LOCAL, MINIO}
}
