package com.hiox.agent.tool;

import com.hiox.model.chat.ToolDeclaration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 工具注册表：按名查找 + 一次性转译全部工具声明给模型网关。 */
public final class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public synchronized void register(Tool tool) {
        var spec = tool.spec();
        var prev = tools.put(spec.name(), tool);
        if (prev != null) {
            log.warn("[tools] '{}' 已被新实现覆盖: {} -> {}",
                    spec.name(), prev.getClass().getSimpleName(), tool.getClass().getSimpleName());
        } else {
            log.info("[tools] registered '{}'", spec.name());
        }
    }

    public Optional<Tool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    /** 转译为模型协议的工具声明。 */
    public List<ToolDeclaration> declarations() {
        List<ToolDeclaration> out = new ArrayList<>();
        for (Tool t : tools.values()) {
            var s = t.spec();
            out.add(new ToolDeclaration(s.name(), s.description(), s.parametersSchema()));
        }
        return out;
    }
}
