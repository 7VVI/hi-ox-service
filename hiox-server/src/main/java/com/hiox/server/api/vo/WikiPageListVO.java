package com.hiox.server.api.vo;

import java.util.List;

/**
 * Wiki 页面列表 VO。
 */
public record WikiPageListVO(
        /** 页面总数 */
        int total,
        /** 页面清单 */
        List<WikiPageItemVO> pages) {
}
