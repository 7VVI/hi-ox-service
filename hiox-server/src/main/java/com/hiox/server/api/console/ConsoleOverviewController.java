package com.hiox.server.api.console;

import com.hiox.common.response.Result;
import com.hiox.common.response.ResponseHelper;
import com.hiox.storage.mysql.vo.ConsoleOverviewVO;
import com.hiox.server.service.console.ConsoleOverviewService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 概览接口：会话/FAQ/知识库规模。
 */
@RestController
@RequestMapping("/admin/api")
public class ConsoleOverviewController {

    private final ConsoleOverviewService overviewService;

    public ConsoleOverviewController(ConsoleOverviewService overviewService) {
        this.overviewService = overviewService;
    }

    @GetMapping("/overview")
    public Result<ConsoleOverviewVO> overview() {
        return ResponseHelper.ok(overviewService.overview());
    }
}
