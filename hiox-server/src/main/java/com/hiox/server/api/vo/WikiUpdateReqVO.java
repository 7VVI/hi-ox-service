package com.hiox.server.api.vo;

import java.util.List;

/**
 * Wiki 页面手工编辑请求 VO。
 */
public record WikiUpdateReqVO(
        /** 页面标题（空 = 保持原标题） */
        String title,
        /** Markdown 正文（[[slug]] 为互链语法） */
        String content,
        /** 别名列表（互链匹配用；null = 保持原别名） */
        List<String> aliases) {
}
