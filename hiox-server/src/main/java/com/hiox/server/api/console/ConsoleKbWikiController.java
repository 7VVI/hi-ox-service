package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.vo.WikiPageDetailVO;
import com.hiox.server.api.vo.WikiPageListVO;
import com.hiox.server.api.vo.WikiRebuildReqVO;
import com.hiox.server.api.vo.WikiRebuildVO;
import com.hiox.server.api.vo.WikiUpdateReqVO;
import com.hiox.server.service.wiki.ConsoleWikiService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Wiki 百科接口（挂在工作台知识库域下）：页面列表/阅读/手工编辑/删除、
 * 重建入队、互链刷新。
 */
@RestController
@RequestMapping("/admin/api/kb/libraries/{libraryId}/wiki")
public class ConsoleKbWikiController {

    private final ConsoleWikiService wikiService;

    public ConsoleKbWikiController(ConsoleWikiService wikiService) {
        this.wikiService = wikiService;
    }

    /** 页面列表（type=SUMMARY/ENTITY/INDEX 过滤；query 模糊匹配标题/slug）。 */
    @GetMapping("/pages")
    public Result<WikiPageListVO> pages(@PathVariable String libraryId,
                                        @RequestParam(defaultValue = "") String type,
                                        @RequestParam(defaultValue = "") String query) {
        return ResponseHelper.ok(wikiService.pages(libraryId, type, query));
    }

    /** 页面详情：正文 + 溯源 + 反链。 */
    @GetMapping("/pages/{pageId}")
    public Result<WikiPageDetailVO> page(@PathVariable String libraryId,
                                         @PathVariable long pageId) {
        return ResponseHelper.ok(wikiService.page(libraryId, pageId));
    }

    /** 手工编辑。 */
    @PutMapping("/pages/{pageId}")
    public Result<WikiPageDetailVO> update(@PathVariable String libraryId,
                                           @PathVariable long pageId,
                                           @RequestBody WikiUpdateReqVO req) {
        return ResponseHelper.ok(wikiService.updatePage(libraryId, pageId, req));
    }

    @DeleteMapping("/pages/{pageId}")
    public Result<Void> delete(@PathVariable String libraryId, @PathVariable long pageId) {
        wikiService.deletePage(libraryId, pageId);
        return ResponseHelper.ok();
    }

    /** 重建 Wiki（body 可选 {docId}）。 */
    @PostMapping("/rebuild")
    public Result<WikiRebuildVO> rebuild(@PathVariable String libraryId,
                                         @RequestBody(required = false) WikiRebuildReqVO req) {
        return ResponseHelper.ok(wikiService.rebuild(libraryId, req == null ? null : req.docId()));
    }

    /** 刷新库级索引与互链（不重新生成页面内容）。 */
    @PostMapping("/refresh-links")
    public Result<WikiPageListVO> refreshLinks(@PathVariable String libraryId) {
        return ResponseHelper.ok(wikiService.refreshLinks(libraryId));
    }
}
