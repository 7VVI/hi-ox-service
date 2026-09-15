package com.hiox.server.api.vo;

/**
 * FAQ 文档导入结果 VO。
 */
public record FaqImportVO(
        /** 导入的文件名 */
        String file,
        /** 实际入库条数 */
        int imported) {
}
