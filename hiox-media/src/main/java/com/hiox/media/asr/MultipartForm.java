package com.hiox.media.asr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * multipart/form-data 组包（JDK HttpClient 未内置该格式，够用即止）。
 * 音/视频转写上传统一套（OpenAI /audio/transcriptions 兼容），供 ASR 供应商复用。
 */
final class MultipartForm {

    /** 一个表单字段：text 字段 fileName 为 null，file 字段携带文件名与媒体类型。 */
    record Part(String name, String fileName, String contentType, byte[] bytes) {
        static Part text(String name, String value) {
            return new Part(name, null, null, value.getBytes(StandardCharsets.UTF_8));
        }

        static Part file(String name, String fileName, String contentType, byte[] bytes) {
            return new Part(name, fileName, contentType, bytes);
        }
    }

    static byte[] build(String boundary, List<Part> parts) throws IOException {
        byte[] dash = "--".getBytes(StandardCharsets.UTF_8);
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        for (Part p : parts) {
            out.write(dash);
            out.write(boundary.getBytes(StandardCharsets.UTF_8));
            out.write(crlf);
            if (p.fileName() == null) {
                out.write(("Content-Disposition: form-data; name=\"" + p.name() + "\"")
                        .getBytes(StandardCharsets.UTF_8));
            } else {
                out.write(("Content-Disposition: form-data; name=\"" + p.name()
                        + "\"; filename=\"" + p.fileName() + "\"\r\n"
                        + "Content-Type: " + p.contentType())
                        .getBytes(StandardCharsets.UTF_8));
            }
            out.write(crlf);
            out.write(crlf);
            out.write(p.bytes());
            out.write(crlf);
        }
        out.write(dash);
        out.write(boundary.getBytes(StandardCharsets.UTF_8));
        out.write("--".getBytes(StandardCharsets.UTF_8));
        out.write(crlf);
        return out.toByteArray();
    }
}