package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.KbDocSliceReqVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbSliceSavedVO;
import com.hiox.server.service.console.ConsoleKbDocumentService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库文档接口：归档列表 / 切片策略设置 / 原文件回源（在线预览）。
 */
@RestController
@RequestMapping("/admin/api/kb/documents")
public class ConsoleKbDocumentController {

    private final ConsoleKbDocumentService documentService;

    public ConsoleKbDocumentController(ConsoleKbDocumentService documentService) {
        this.documentService = documentService;
    }

    @GetMapping
    public Result<List<KbDocVO>> list() {
        return ResponseHelper.ok(documentService.listArchived());
    }

    @PostMapping("/{docId}/slice")
    public Result<KbSliceSavedVO> slice(
            @PathVariable String docId, @RequestBody KbDocSliceReqVO req) {
        return ResponseHelper.ok(documentService.saveSliceConfig(docId, req));
    }

    /** 立即重新切片：按归档原文件与当前配置重跑摄取（解析→切片→向量化）。 */
    @PostMapping("/{docId}/reslice")
    public Result<KbSliceSavedVO> reslice(@PathVariable String docId) {
        return ResponseHelper.ok(documentService.reslice(docId));
    }

    /** 原文件回源（inline 输出二进制，不走 Result 封装）。 */
    @GetMapping("/{docId}/file")
    public ResponseEntity<byte[]> file(@PathVariable String docId) {
        return documentService.loadFile(docId);
    }

    /** 在线预览（新窗口打开）：PDF/文本/图片原生渲染；Office 渲染 HTML 预览页；未知类型 415。 */
    @GetMapping("/{docId}/preview")
    public ResponseEntity<byte[]> preview(@PathVariable String docId) {
        return documentService.preview(docId);
    }

    /** 原文件下载（attachment 输出）。 */
    @GetMapping("/{docId}/download")
    public ResponseEntity<byte[]> download(@PathVariable String docId) {
        return documentService.download(docId);
    }

    /** 重命名文档（更新展示标题）。 */
    @PostMapping("/{docId}/rename")
    public Result<Void> rename(@PathVariable String docId,
                               @RequestBody com.hiox.server.api.vo.KbRenameReqVO req) {
        documentService.rename(docId, req.title());
        return ResponseHelper.ok();
    }
}
