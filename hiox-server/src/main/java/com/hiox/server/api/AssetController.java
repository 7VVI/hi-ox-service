package com.hiox.server.api;

import com.hiox.server.service.AssetStore;
import com.hiox.storage.oss.MinioObjectStorage;
import com.hiox.storage.oss.ObjectStorage;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.time.Duration;

/** 上传与资产读取（图片识图/语音转写的数据入口）。 */
@RestController
@RequestMapping("/api/v1")
public class AssetController {

    private final AssetStore assets;
    private final ObjectStorage storage;

    public AssetController(AssetStore assets, ObjectStorage storage) {
        this.assets = assets;
        this.storage = storage;
    }

    @PostMapping(value = "/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AssetStore.AssetInfo upload(@RequestPart("file") MultipartFile file) {
        return assets.save(file);
    }

    /**
     * 资产回源：
     * - local 模式：本地文件直接流式返回；
     * - minio 模式：302 到限时预签名 URL（私有桶防外链，架构 §12）。
     */
    @GetMapping("/assets/{id}")
    public ResponseEntity<?> asset(@PathVariable String id) {
        var e = assets.loadEntry(id);

        if (storage instanceof MinioObjectStorage minio) {
            String url = minio.presignedGet(e.ossKey(), Duration.ofSeconds(900));
            return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).build();
        }
        if (e.localPath() != null) {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(e.contentType()))
                    .body(new FileSystemResource(e.localPath()));
        }
        var resource = new org.springframework.core.io.ByteArrayResource(e.data());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(e.contentType()))
                .body(resource);
    }
}
