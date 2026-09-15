package com.hiox.server.service;

import org.springframework.web.multipart.MultipartFile;

/**
 * 资产服务接口（图片/语音/文件的统一入口）。
 * 字节全部经 ObjectStorage：local 模式落磁盘目录，minio 模式进私有桶。
 * 元数据索引仅记录 contentType/kind 等展示字段（云端资产的字节真源在桶里）。
 */
public interface AssetStore {

    record AssetInfo(String assetId, String kind /*image|audio|file*/,
                     String contentType, long bytes) {
    }

    record Entry(String ossKey, String contentType, long size, String kind) {
    }

    record LoadedEntry(String ossKey, byte[] data, String contentType, long size,
                       String kind, java.nio.file.Path localPath /*仅本地实现非空*/) {
    }

    record LegacyEntry(String contentType) {
    }

    AssetInfo save(MultipartFile file);

    /** 会话侧音频读取等内部用途。 */
    byte[] readBytes(String assetId);

    /** 对外回源 URL：local=站内路径；minio=限时签名链接。 */
    String publicUrl(String assetId);

    LoadedEntry loadEntry(String assetId);

    /** @deprecated 兼容旧调用；新代码使用 loadEntry/readBytes */
    @Deprecated
    LegacyEntry load(String assetId);
}
