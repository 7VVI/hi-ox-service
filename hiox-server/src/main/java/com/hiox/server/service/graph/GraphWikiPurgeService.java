package com.hiox.server.service.graph;

/**
 * 图谱 / Wiki 派生数据的级联清理门面接口：文档删除、库删除时同步清理
 * Neo4j 子图 + MySQL wiki 页 + Milvus wiki 向量镜像。
 * 全部 best-effort：清理失败只告警（派生数据可随时重建，不阻塞删除主链路）。
 */
public interface GraphWikiPurgeService {

    /** 文档删除/重传前调用：摘除该文档对图谱的贡献并删除派生 wiki 页。 */
    void purgeDoc(String libraryId, String docId);

    /** 库删除时调用：清空该库子图与全部 wiki 页。 */
    void purgeLibrary(String libraryId);
}
