package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.KbChunkPageVO;
import com.hiox.storage.mysql.vo.KbLibraryDetailVO;
import com.hiox.storage.mysql.vo.KbLibraryIdVO;
import com.hiox.storage.mysql.vo.KbLibrarySaveReqVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import com.hiox.server.service.console.ConsoleKbLibraryService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库实体接口：库 CRUD + 库内文档清单 + 切片浏览。
 */
@RestController
@RequestMapping("/admin/api/kb/libraries")
public class ConsoleKbLibraryController {

    private final ConsoleKbLibraryService libraryService;

    public ConsoleKbLibraryController(ConsoleKbLibraryService libraryService) {
        this.libraryService = libraryService;
    }

    @GetMapping
    public Result<List<KbLibraryVO>> list() {
        return ResponseHelper.ok(libraryService.list());
    }

    @PostMapping
    public Result<KbLibraryIdVO> save(@RequestBody KbLibrarySaveReqVO req) {
        return ResponseHelper.ok(libraryService.save(req));
    }

    @DeleteMapping("/{libraryId}")
    public Result<Void> delete(@PathVariable String libraryId) {
        libraryService.delete(libraryId);
        return ResponseHelper.ok();
    }

    @GetMapping("/{libraryId}/documents")
    public Result<KbLibraryDetailVO> documents(@PathVariable String libraryId) {
        return ResponseHelper.ok(libraryService.detailWithDocuments(libraryId));
    }

    /** 文档切片分页（q 模糊匹配标题/正文；chunk_id 升序 = 切片顺序）。 */
    @GetMapping("/documents/{docId}/chunks")
    public Result<KbChunkPageVO> chunks(@PathVariable String docId,
                                        @RequestParam(defaultValue = "") String query,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "50") int size) {
        return ResponseHelper.ok(libraryService.chunkPage(docId, query, page, size));
    }
}
