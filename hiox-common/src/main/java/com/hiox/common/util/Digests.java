package com.hiox.common.util;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 摘要工具：内容寻址主键/去重键用（如知识库文档 docId = sha256）。
 */
public final class Digests {

    private Digests() {
    }

    /** SHA-256 十六进制小写（64 位）。 */
    public static String sha256Hex(byte[] data) {
        return hex(digest("SHA-256", data));
    }

    /** MD5 十六进制小写（32 位；仅用于非安全场景如内容摘要键）。 */
    public static String md5Hex(byte[] data) {
        return hex(digest("MD5", data));
    }

    private static byte[] digest(String algorithm, byte[] data) {
        try {
            return MessageDigest.getInstance(algorithm).digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " 不可用", e);
        }
    }

    private static String hex(byte[] bytes) {
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
              .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
