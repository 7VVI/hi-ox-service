package com.hiox.server.api.console;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.retrieve.HybridFusion;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.vo.KbSearchHitVO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 知识库检索测试：与线上问答完全同口径——并行调全部注册检索器后经
 * {@link HybridFusion}（RRF 融合 + 可选重排精排）出证据，供管理后台「检索测试」页签验证召回效果。
 */
@RestController
@RequestMapping("/admin/api/kb")
public class ConsoleKbSearchController {

    private final ExtensionRegistry registry;
    private final HybridFusion fusion;

    public ConsoleKbSearchController(ExtensionRegistry registry, HybridFusion fusion) {
        this.registry = registry;
        this.fusion = fusion;
    }

    @GetMapping("/search")
    public Result<List<KbSearchHitVO>> search(@RequestParam("q") String q,
                                              @RequestParam(defaultValue = "8") int topK) {
        int k = Math.max(1, Math.min(topK, 20));
        String query = q == null ? "" : q.trim();
        // 各路多取一倍进候选池，融合排序后取 topK——与 EvidencePrefetchStep 同一融合器
        var lanes = new ArrayList<List<RetrievedChunk>>(registry.all(Retriever.class).size());
        for (Retriever r : registry.all(Retriever.class)) {
            lanes.add(r.search(query, k * 2, Duration.ofMillis(1500)));
        }
        List<RetrievedChunk> fused = fusion.fuse(query, lanes, k);

        var out = new ArrayList<KbSearchHitVO>(fused.size());
        for (RetrievedChunk rc : fused) {
            out.add(new KbSearchHitVO(rc.docId() == null ? "" : rc.docId(),
                    rc.title() == null ? "" : rc.title(),
                    rc.snippet() == null ? "" : rc.snippet(),
                    rc.pageNo() == null ? 0 : rc.pageNo(),
                    rc.score()));
        }
        return ResponseHelper.ok(out);
    }
}
