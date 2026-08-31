package com.hiox.storage.oss;

import com.hiox.common.HioxException;
import com.hiox.common.ErrorCode;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.time.Duration;

/**
 * S3 兼容对象存储实现（MinIO / 阿里 OSS 兼容端点 / 腾讯 COS 兼容端点）。
 * 默认私有桶：对外一律走限时预签名 URL（15 分钟），符合架构 §12 防外链原则。
 */
public final class MinioObjectStorage implements ObjectStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioObjectStorage.class);

    private final MinioClient write;          // 上传/建桶用
    private final MinioClient presignTarget;  // 预签名用（可用独立外网 endpoint）
    private final String bucket;
    private final int presignSeconds;

    public MinioObjectStorage(String endpoint, String accessKey, String secretKey,
                              String bucket, int presignSeconds, String publicEndpoint) {
        this.write = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
        this.presignTarget = (publicEndpoint == null || publicEndpoint.isBlank())
                ? this.write
                : MinioClient.builder()
                        .endpoint(publicEndpoint)
                        .credentials(accessKey, secretKey)
                        .build();
        this.bucket = bucket;
        this.presignSeconds = Math.max(60, presignSeconds);
        ensureBucket();
    }

    private void ensureBucket() {
        try {
            boolean exists = write.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                write.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("[minio] bucket '{}' created", bucket);
            }
        } catch (Exception e) {
            log.warn("[minio] bucket check failed（启动允许降级，首次上传时再报错）: {}", e.getMessage());
        }
    }

    @Override
    public String put(String key, byte[] data, String contentType) {
        try (var in = new ByteArrayInputStream(data)) {
            write.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .stream(in, data.length, -1)
                    .build());
            return key;
        } catch (Exception e) {
            throw new HioxException(ErrorCode.INTERNAL_ERROR, "对象上传失败: " + e.getMessage());
        }
    }

    @Override
    public byte[] get(String key) {
        try (var is = write.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            return is.readAllBytes();
        } catch (Exception e) {
            throw new HioxException(ErrorCode.ASSET_NOT_FOUND, "对象读取失败 %s: %s".formatted(key, e.getMessage()));
        }
    }

    @Override
    public boolean exists(String key) {
        try {
            presignTarget.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public Kind kind() {
        return Kind.MINIO;
    }

    @Override
    public String publicUrl(String key) {
        return presignedGet(key, Duration.ofSeconds(presignSeconds));
    }

    /** 显式按秒设置过期时间的预签名重载。 */
    public String presignedGet(String key, Duration ttl) {
        try {
            return presignTarget.getPresignedObjectUrl(
                    io.minio.GetPresignedObjectUrlArgs.builder()
                            .method(io.minio.http.Method.GET)
                            .bucket(bucket)
                            .object(key)
                            .expiry(Math.max(1, (int) ttl.toSeconds()))
                            .build());
        } catch (Exception e) {
            throw new HioxException(ErrorCode.INTERNAL_ERROR, "预签名失败: " + e.getMessage());
        }
    }
}
