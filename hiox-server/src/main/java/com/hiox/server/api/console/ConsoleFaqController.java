package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.FaqDeleteReqVO;
import com.hiox.storage.mysql.vo.FaqListVO;
import com.hiox.storage.mysql.vo.FaqSaveReqVO;
import com.hiox.server.service.console.ConsoleFaqService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * FAQ 管理接口：列表 / 保存 / 删除。
 */
@RestController
@RequestMapping("/admin/api/faq")
public class ConsoleFaqController {

    private final ConsoleFaqService faqService;

    public ConsoleFaqController(ConsoleFaqService faqService) {
        this.faqService = faqService;
    }

    @GetMapping
    public Result<FaqListVO> list(@RequestParam(defaultValue = "") String query,
                                  @RequestParam(defaultValue = "200") int limit) {
        return ResponseHelper.ok(faqService.list(query, limit));
    }

    @PostMapping
    public Result<Void> save(@RequestBody FaqSaveReqVO req) {
        faqService.save(req);
        return ResponseHelper.ok();
    }

    @PostMapping("/delete")
    public Result<Void> delete(@RequestBody FaqDeleteReqVO req) {
        faqService.delete(req);
        return ResponseHelper.ok();
    }

    /** 启停（enabled=false 时检索自动过滤）。 */
    @PostMapping("/{id}/status")
    public Result<Void> setStatus(@PathVariable String id,
                                  @RequestBody com.hiox.server.api.vo.FaqStatusReqVO req) {
        faqService.setStatus(id, req.enabled());
        return ResponseHelper.ok();
    }
}
