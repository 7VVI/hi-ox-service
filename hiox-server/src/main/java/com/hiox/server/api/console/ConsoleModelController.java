package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.ModelConfigSaveReqVO;
import com.hiox.storage.mysql.vo.ModelConfigVO;
import com.hiox.storage.mysql.vo.ModelReloadVO;
import com.hiox.server.service.console.ModelConfigService;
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
 * 模型管理接口：对话模型（兜底链）与向量模型的持久化配置 + 热生效。
 */
@RestController
@RequestMapping("/admin/api/models")
public class ConsoleModelController {

    private final ModelConfigService modelConfigService;

    public ConsoleModelController(ModelConfigService modelConfigService) {
        this.modelConfigService = modelConfigService;
    }

    @GetMapping("/chat")
    public Result<List<ModelConfigVO>> listChat() {
        return ResponseHelper.ok(modelConfigService.listChat());
    }

    @PostMapping("/chat")
    public Result<ModelReloadVO> saveChat(@RequestBody ModelConfigSaveReqVO req) {
        return ResponseHelper.ok(modelConfigService.saveChat(req));
    }

    @GetMapping("/embed")
    public Result<List<ModelConfigVO>> listEmbed() {
        return ResponseHelper.ok(modelConfigService.listEmbed());
    }

    @PostMapping("/embed")
    public Result<ModelReloadVO> saveEmbed(@RequestBody ModelConfigSaveReqVO req) {
        return ResponseHelper.ok(modelConfigService.saveEmbed(req));
    }

    @GetMapping("/rerank")
    public Result<List<ModelConfigVO>> listRerank() {
        return ResponseHelper.ok(modelConfigService.listRerank());
    }

    @PostMapping("/rerank")
    public Result<ModelReloadVO> saveRerank(@RequestBody ModelConfigSaveReqVO req) {
        return ResponseHelper.ok(modelConfigService.saveRerank(req));
    }

    @DeleteMapping("/{id}")
    public Result<ModelReloadVO> delete(@PathVariable String id) {
        return ResponseHelper.ok(modelConfigService.delete(id));
    }

    /** 连通性测试：真实发起一次最小请求，返回耗时与结果（不依赖启用状态，不影响在线链）。 */
    @PostMapping("/{id}/test")
    public Result<com.hiox.storage.mysql.vo.ModelTestVO> test(@PathVariable String id) {
        return ResponseHelper.ok(modelConfigService.test(id));
    }

    @PostMapping("/{id}/enabled")
    public Result<ModelReloadVO> setEnabled(@PathVariable String id,
                                            @RequestParam(defaultValue = "true") boolean enabled) {
        return ResponseHelper.ok(modelConfigService.setEnabled(id, enabled));
    }
}
