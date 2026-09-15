package com.hiox.server.service;

/**
 * FAQ 导入服务接口：后台「问答管理」上传的 FAQ 文档 → Tika 解析 → 问答对切分 →
 * 结构化抽取/去重 → Milvus 幂等写入（按 source 覆盖，同名重导不产生脏数据）。
 * FAQ 只从这里进入系统（目录扫描灌库已移除）。
 */
public interface FaqIngestService {

    /**
     * 导入单个 FAQ 文档（doc/docx/md/txt）：Tika 解析 → 问答对切分 → 去重 → Milvus 幂等写入。
     * source 取文件名去扩展名，同名重导 = 幂等覆盖。
     *
     * @return 入库条数
     */
    int ingestFile(String fileName, byte[] data) throws Exception;
}
