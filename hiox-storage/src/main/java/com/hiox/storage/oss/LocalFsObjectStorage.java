package com.hiox.storage.oss;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 本地文件系统对象存储（开发/单机默认；目录即桶）。 */
public final class LocalFsObjectStorage implements ObjectStorage {

    private final Path root;

    public LocalFsObjectStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建存储根目录 " + root, e);
        }
    }

    private Path resolve(String key) {
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("非法对象键: " + key);
        }
        return p;
    }

    @Override
    public String put(String key, byte[] data, String contentType) {
        try {
            Path p = resolve(key);
            Files.createDirectories(p.getParent());
            Files.write(p, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("对象写入失败: " + key + ", " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] get(String key) {
        try {
            return Files.readAllBytes(resolve(key));
        } catch (IOException e) {
            throw new IllegalArgumentException("对象不存在或不可读: " + key);
        }
    }

    @Override
    public boolean exists(String key) {
        return Files.exists(resolve(key));
    }

    @Override
    public String publicUrl(String key) {
        // 站内回源路径，配合本地图形网关即可预览/下载
        return "/api/v1/assets/" + key;
    }

    @Override
    public Path toLocalPath(String key) {
        return resolve(key);
    }

    @Override
    public Kind kind() {
        return Kind.LOCAL;
    }
}
