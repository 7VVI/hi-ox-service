package com.hiox.agent.tool;

import com.hiox.model.chat.ToolDeclaration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 工具注册表：按名查找 + 一次性转译工具声明给模型网关。 */
public final class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    /** 即时工具：随每次请求的 tools 数组下发，模型可直接调用。 */
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    /** 延迟工具：不进请求的 tools 数组，只在系统提示词目录中列出（按需 reveal 后才可调用）。 */
    private final Map<String, AgentTool> deferredTools = new LinkedHashMap<>();

    public synchronized void register(AgentTool tool) {
        var spec = tool.spec();
        var prev = tools.put(spec.name(), tool);
        if (prev != null) {
            log.warn("[tools] '{}' 已被新实现覆盖: {} -> {}",
                    spec.name(), prev.getClass().getSimpleName(), tool.getClass().getSimpleName());
        } else {
            log.info("[tools] registered '{}'", spec.name());
        }
    }

    /** 注册延迟工具：只进系统提示词的延迟目录，不随请求下发。 */
    public synchronized void registerDeferred(AgentTool tool) {
        var spec = tool.spec();
        if (tools.containsKey(spec.name())) {
            throw new IllegalArgumentException("工具 '" + spec.name() + "' 已注册为即时工具");
        }
        var prev = deferredTools.put(spec.name(), tool);
        if (prev != null) {
            log.warn("[tools] deferred '{}' 已被新实现覆盖", spec.name());
        } else {
            log.info("[tools] registered deferred '{}'", spec.name());
        }
    }

    public Optional<AgentTool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** 该工具是否为只读并行安全（同轮多个此类调用可并发执行）；未知工具视为否。 */
    public synchronized boolean isParallelSafe(String name) {
        AgentTool t = tools.get(name);
        return t != null && t.policy().parallelSafe();
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    /** 即时工具声明（随请求下发）。延迟工具不在其中。 */
    public List<ToolDeclaration> declarations() {
        return declarationsOf(tools.values());
    }

    /** 延迟工具全量声明（渲染系统提示词目录用；注册序即展示序，恒定不重排）。 */
    public List<ToolDeclaration> deferredDeclarations() {
        return declarationsOf(deferredTools.values());
    }

    private static List<ToolDeclaration> declarationsOf(Iterable<AgentTool> list) {
        List<ToolDeclaration> out = new ArrayList<>();
        for (Tool t : list) {
            var s = t.spec();
            out.add(new ToolDeclaration(s.name(), s.description(), s.parametersSchema()));
        }
        return out;
    }
}