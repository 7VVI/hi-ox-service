package com.hiox.server.service.kb;

import com.hiox.server.api.vo.KbStatsVO;
import com.hiox.server.api.vo.KbUploadVO;

/**
 * 知识库文档运营服务（AdminController 的知识库业务下沉）：
 * 上传摄取（sha256 内容寻址去重）/ 统计 / 删除。
 * 原文件预览回源在 ConsoleKbDocumentService（控制台侧）。
 */
public interface KbDocumentAdminService {

    /**
     * 上传文档：sha256 → 切片策略解析 → 摄取 → 挂库 → 归档，全链路编排。
     *
     * @param fileName    原始文件名（含后缀）
     * @param data        文件字节
     * @param contentType MIME（可空）
     * @param title       展示标题（空 = 文件名去后缀）
     * @param libraryId   挂载的知识库（可空 = 未归类）
     * @param sliceMode   切片策略（空 = AUTO 动态解析）
     * @param sliceConfig CUSTOM 策略参数 JSON（可空）
     */
    KbUploadVO upload(String fileName, byte[] data, String contentType,
                      String title, String libraryId, String sliceMode, String sliceConfig);

    /** 知识库统计：总分块数 + 各文档分块数。 */
    KbStatsVO stats();

    /** 删除文档（kb_document 行 + 级联 chunks + 向量镜像）；文档不存在抛 404 业务异常。 */
    void delete(String docId);
}
