package com.hiox.agent.hook;

import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 内置审计 Hook：DEBUG 记录每次工具调用的入参与最终观察文本。
 * 同时是 {@link ToolHook} before/after 两阶段用法的参考实现。
 */
@Capability(value = ToolHook.class, priority = 900)
public final class AuditToolHook implements ToolHook {

    private static final Logger log = LoggerFactory.getLogger(AuditToolHook.class);

    @Override
    public String name() {
        return "tool-audit";
    }

    @Override
    public Before beforeTool(ToolCall call) {
        log.debug("[hook:audit] before {} args={}", call.toolName(), call.argsJson());
        return Before.proceed();
    }

    @Override
    public String afterTool(ToolCall call, String observation) {
        log.debug("[hook:audit] after {} obs={}", call.toolName(), observation);
        return observation;
    }
}