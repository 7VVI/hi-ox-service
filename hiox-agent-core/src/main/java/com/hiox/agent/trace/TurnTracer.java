package com.hiox.agent.trace;

import com.hiox.common.Ids;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单 Turn 的 Span 树构建器（挂在 TurnContext 上，回合生命周期内使用）。
 * 线程模型：llm.call 由回合主线程单线程推进；工具 span 在并行执行线程里创建——
 * 因此全部方法同步（synchronized），span 之间用父 spanId 关联（而非栈），
 * 天然支持并行工具各自挂到同一父节点下。
 */
public final class TurnTracer {

    private final List<Span> spans = new ArrayList<>();
    private final Map<String, String> parentByThreadlessRoot = new LinkedHashMap<>();
    private volatile Span root;

    /** 开启根 span（turn 级）。 */
    public synchronized Handle startRoot(String name, Map<String, Object> meta) {
        String id = Ids.id("sp");
        Span s = Span.of(id, null, name, "TURN", System.nanoTime(), 0, "RUNNING", meta);
        spans.add(s);
        root = s;
        return new Handle(id);
    }

    /**
     * 开启一个 Step span：挂到指定父 span 下（传 null 挂根）。
     * 返回句柄可跨线程携带（并行工具执行线程内 end 即可，构建器内部已同步）。
     */
    public synchronized Handle start(String parentId, String name, String kind,
                                     Map<String, Object> meta) {
        String id = Ids.id("sp");
        String parent = parentId != null ? parentId : (root == null ? null : root.spanId());
        Span s = Span.of(id, parent, name, kind, System.nanoTime(), 0, "RUNNING", meta);
        spans.add(s);
        return new Handle(id);
    }

    public synchronized String rootId() {
        return root == null ? null : root.spanId();
    }

    /** 结束一个 span（任意线程调用）。 */
    public synchronized void end(String spanId, String status, Map<String, Object> extraMeta) {
        for (int i = 0; i < spans.size(); i++) {
            Span s = spans.get(i);
            if (!s.spanId().equals(spanId)) {
                continue;
            }
            long dur = (System.nanoTime() - s.startNanos()) / 1_000_000L;
            Map<String, Object> meta = new LinkedHashMap<>(s.meta());
            if (extraMeta != null) {
                meta.putAll(extraMeta);
            }
            spans.set(i, Span.of(s.spanId(), s.parentId(), s.name(), s.kind(),
                    s.startNanos(), Math.max(dur, 0), status, meta));
            return;
        }
    }

    /** 拍平快照（树关系在 parentId 里）。 */
    public synchronized List<Span> snapshot() {
        return List.copyOf(spans);
    }

    /** 手动收尾：结束仍处于 RUNNING 的所有 span（兜底，防泄漏状态误读）。 */
    public synchronized void closeAllRunning(String status) {
        for (int i = 0; i < spans.size(); i++) {
            Span s = spans.get(i);
            if ("RUNNING".equals(s.status())) {
                long dur = (System.nanoTime() - s.startNanos()) / 1_000_000L;
                spans.set(i, Span.of(s.spanId(), s.parentId(), s.name(), s.kind(),
                        s.startNanos(), Math.max(dur, 0), status, s.meta()));
            }
        }
    }

    /** Span 句柄：仅持 id，end 时携带状态与补充元数据。 */
    public record Handle(String spanId) {

        public void end(TurnTracer tracer, String status, Map<String, Object> extraMeta) {
            tracer.end(spanId, status, extraMeta);
        }
    }
}
