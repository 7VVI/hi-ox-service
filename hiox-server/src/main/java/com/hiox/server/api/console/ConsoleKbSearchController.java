package com.hiox.server.api.console;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库检索测试：走与线上问答相同的检索器扩展链（全局混合检索池），
 * 供管理后台「检索测试」页签验证召回效果。
 */
@RestController
@RequestMapping("/admin/api/kb")
public class ConsoleKbSearchController {

    private final ExtensionRegistry registry;

    public ConsoleKbSearchController(ExtensionRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/search")
    public Result<List<Map<String, Object>>> search(@RequestParam("q") String q,
                                                    @RequestParam(defaultValue = "8") int topK) {
        int k = Math.max(1, Math.min(topK, 20));
        List<RetrievedChunk> merged = new ArrayList<>();
        for (Retriever r : registry.all(Retriever.class)) {
            // 多取一倍再归并排序，任何单个检索器的偏差不影响最终 topK
            merged.addAll(r.search(q, k * 2, Duration.ofMillis(1500)));
        }
        merged.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());

        List<Map<String, Object>> out = new ArrayList<>();
        for (RetrievedChunk rc : merged) {
            if (out.size() >= k) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", rc.docId() == null ? "" : rc.docId());
            m.put("title", rc.title() == null ? "" : rc.title());
            m.put("snippet", rc.snippet() == null ? "" : rc.snippet());
            m.put("pageNo", rc.pageNo() == null ? 0 : rc.pageNo());
            m.put("score", rc.score());
            out.add(m);
        }
        return ResponseHelper.ok(out);
    }
}
