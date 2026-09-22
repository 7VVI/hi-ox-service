package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.KbDocSliceReqVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbSliceSavedVO;
import org.springframework.http.ResponseEntity;

import java.util.List;

/** 知识库文档服务：归档清单 / 切片策略 / 原文件预览回源。 */
public interface ConsoleKbDocumentService {

    /** 归档文档清单（DB 不可用时降级 chunk 推导）。 */
    List<KbDocVO> listArchived();

    /** 保存文档切片策略，返回实际生效模式（AUTO 解析为库默认）。 */
    KbSliceSavedVO saveSliceConfig(String docId, KbDocSliceReqVO req);

    /**
     * 立即重新切片：按已归档原文件与当前切片配置，把任务置回队列由摄取 Worker 重跑
     * （解析→切片→向量化→派生任务）。用于存量文档吃到切片器修复/新配置。
     */
    KbSliceSavedVO reslice(String docId);

    /** 原文件回源（inline 响应）；未归档抛 404 业务异常。 */
    ResponseEntity<byte[]> loadFile(String docId);

    /** 重命名文档（更新展示标题）。 */
    void rename(String docId, String title);

    /** 原文件下载（attachment 响应）；未归档抛 404 业务异常。 */
    ResponseEntity<byte[]> download(String docId);

    /**
     * 在线预览（新窗口打开）：按类型分流——PDF/文本/图片 inline 原样回源（浏览器原生渲染）；
     * Office/富文本类服务端抽取文本渲染只读 HTML 预览页；未知类型抛 415。
     */
    ResponseEntity<byte[]> preview(String docId);
}
