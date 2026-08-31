package com.hiox.common;

import java.security.SecureRandom;
import java.util.UUID;

/** 短 ID 生成：前缀 + 时间因子36进制 + 随机尾巴，可读且不易碰撞。 */
public final class Ids {

    private static final SecureRandom RND = new SecureRandom();

    private Ids() {
    }

    public static String shortId() {
        return Long.toString(System.currentTimeMillis(), 36) + "_" + randomPart(6);
    }

    public static String id(String prefix) {
        return prefix + "_" + shortId();
    }

    public static String randomPart(int len) {
        char[] buf = new char[len];
        for (int i = 0; i < len; i++) {
            buf[i] = "abcdefghijklmnopqrstuvwxyz0123456789".charAt(RND.nextInt(36));
        }
        return new String(buf);
    }

    public static String uuid() {
        return UUID.randomUUID().toString();
    }
}
