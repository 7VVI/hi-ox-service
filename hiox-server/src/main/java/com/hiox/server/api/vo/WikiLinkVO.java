package com.hiox.server.api.vo;

/**
 * Wiki 页面互链引用 VO（链入/链出条目）。
 */
public record WikiLinkVO(
        /** 目标页面 slug */
        String slug,
        /** 目标页面标题（slug 在库内无对应页面时回显 slug 本身） */
        String title) {
}
