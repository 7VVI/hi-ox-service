package com.hiox.server.api;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.media.asr.AsrDispatcher;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.failover.FailoverChain;
import com.hiox.server.api.vo.FaqReingestVO;
import com.hiox.server.api.vo.KbDeleteVO;
import com.hiox.server.api.vo.KbStatsVO;
import com.hiox.server.api.vo.KbUploadVO;
import com.hiox.server.api.vo.ModelHealthVO;
import com.hiox.server.api.vo.PluginToggleVO;
import com.hiox.server.service.FaqIngestService;
import com.hiox.server.service.kb.KbDocumentAdminService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 运维端点（生产环境应在网关层加管理员鉴权）。
 * 只做参数接收 + 委托 service + Result 包装；业务编排与降级策略在 service 层。
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final ExtensionRegistry registry;
    private final ToolRegistry tools;
    private final ChatModelClient modelChain;
    private final AsrDispatcher asr;
    private final FaqIngestService faqIngest;
    private final KbDocumentAdminService kbDocumentAdminService;

    public AdminController(ExtensionRegistry registry, ToolRegistry tools,
                           ChatModelClient modelChain, AsrDispatcher asr,
                           FaqIngestService faqIngest,
                           KbDocumentAdminService kbDocumentAdminService) {
        this.registry = registry;
        this.tools = tools;
        this.modelChain = modelChain;
        this.asr = asr;
        this.faqIngest = faqIngest;
        this.kbDocumentAdminService = kbDocumentAdminService;
    }

    // ------------------------------------------------------------- FAQ / 插件 / 模型健康

    /** 手动重灌 FAQ 知识库（docs/faq 全量 docx，按 source 幂等覆盖）。 */
    @PostMapping("/faq/reingest")
    public FaqReingestVO reingestFaq() {
        return new FaqReingestVO("started", faqIngest.ingestAll());
    }

    /** 导入单个 FAQ 文档（doc/docx/md/txt）：Tika 解析 → 问答对切分 → Milvus 幂等写入。 */
    @PostMapping(value = "/faq/import", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<java.util.Map<String, Object>> importFaqDoc(
            @RequestPart("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new com.hiox.server.api.common.ConsoleException("请选择要导入的文件", 400);
        }
        String name = file.getOriginalFilename() == null ? "import.txt" : file.getOriginalFilename();
        String lower = name.toLowerCase();
        if (!(lower.endsWith(".doc") || lower.endsWith(".docx")
                || lower.endsWith(".md") || lower.endsWith(".txt"))) {
            throw new com.hiox.server.api.common.ConsoleException(
                    "仅支持 doc / docx / md / txt 格式文件", 400);
        }
        try {
            int n = faqIngest.ingestFile(name, file.getBytes());
            return ResponseHelper.ok(java.util.Map.of(
                    "file", name,
                    "imported", n));
        } catch (com.hiox.server.api.common.ConsoleException e) {
            throw e;
        } catch (Exception e) {
            throw new com.hiox.server.api.common.ConsoleException("FAQ 导入失败：" + e.getMessage(), 500);
        }
    }

    @GetMapping("/plugins")
    public List<ExtensionRegistry.PluginSnapshot> plugins() {
        return registry.snapshot();
    }

    @PostMapping("/plugins/{pluginIdOrSimpleName}/disable")
    public ResponseEntity<PluginToggleVO> disable(@PathVariable String pluginIdOrSimpleName) {
        boolean ok = registry.disable(pluginIdOrSimpleName);
        return ok ? ResponseEntity.ok(PluginToggleVO.disabled(pluginIdOrSimpleName))
                : ResponseEntity.notFound().build();
    }

    @PostMapping("/plugins/{pluginIdOrSimpleName}/enable")
    public ResponseEntity<PluginToggleVO> enable(@PathVariable String pluginIdOrSimpleName) {
        boolean ok = registry.enable(pluginIdOrSimpleName);
        return ok ? ResponseEntity.ok(PluginToggleVO.enabled(pluginIdOrSimpleName))
                : ResponseEntity.notFound().build();
    }

    @GetMapping("/tools")
    public List<String> toolNames() {
        return tools.declarations().stream()
                .map(declaration -> declaration.name())
                .toList();
    }

    @GetMapping("/models/health")
    public ModelHealthVO modelHealth() {
        List<com.hiox.server.api.vo.BreakerSnapshotVO> chainBreakers =
                modelChain instanceof FailoverChain fc
                ? fc.breakerSnapshots().stream()
                .map(s -> new com.hiox.server.api.vo.BreakerSnapshotVO(
                        s.name(), s.state(), s.samples(), s.failures()))
                .toList()
                : List.of();
        return new ModelHealthVO(
                modelChain.descriptor().name(), chainBreakers, asr.availableProviders());
    }

    // ------------------------------------------------------------- 知识库（业务委托 KbDocumentAdminService）

    /** 上传文档：sha256 内容寻址去重（同内容重传 = 覆盖 + version+1 + 重新切片）。 */
    @PostMapping(value = "/kb/documents", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KbUploadVO> uploadKbDoc(@RequestPart("file") MultipartFile file,
                                          @RequestParam(required = false) String title,
                                          @RequestParam(required = false) String libraryId,
                                          @RequestParam(required = false) String sliceMode,
                                          @RequestParam(required = false) String sliceConfig) {
        byte[] data;
        try {
            data = file.getBytes();
        } catch (java.io.IOException e) {
            // 唯一的受检异常就地转业务异常（全局处理器收敛输出）
            throw new com.hiox.server.api.common.ConsoleException("读取上传文件失败", 500);
        }
        KbUploadVO vo = kbDocumentAdminService.upload(
                file.getOriginalFilename(), data, file.getContentType(),
                title, libraryId, sliceMode, sliceConfig);
        return ResponseHelper.ok(vo);
    }

    @GetMapping("/kb/stats")
    public Result<KbStatsVO> kbStats() {
        return ResponseHelper.ok(kbDocumentAdminService.stats());
    }

    @DeleteMapping("/kb/documents/{docId}")
    public Result<KbDeleteVO> deleteKbDoc(@PathVariable String docId) {
        kbDocumentAdminService.delete(docId);
        return ResponseHelper.ok(new KbDeleteVO(docId));
    }
}
