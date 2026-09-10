package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 工具执行沙箱（架构文档 §8.3，"组件可以失败，回合必须闭环"）：
 * <ul>
 *   <li>Schema 必填校验 —— 非法参数直接返回结构化错误观察，不打到远端；</li>
 *   <li>虚拟线程 + 独立超时 —— 工具挂死不影响主循环；</li>
 *   <li>按工具并发信号量 —— 某类别阻塞不拖垮其他工具；</li>
 *   <li>失败转观察 —— 任何异常/超时都翻译成一段模型可读的失败说明继续对话。</li>
 * </ul>
 */
public final class SandboxedToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(SandboxedToolExecutor.class);

    public enum Status {OK, INVALID_ARGS, TIMEOUT, FAILED, NOT_FOUND}

    /** 单次工具执行的结果。失败时 observation 一定非空（喂回模型的说明）。 */
    public record Outcome(Status status, ToolResult result, String errorDetail) {

        public boolean ok() {
            return status == Status.OK;
        }

        public static Outcome of(ToolResult r) {
            return new Outcome(Status.OK, r, null);
        }

        public static Outcome failed(Status s, String err) {
            return new Outcome(s, null, err);
        }
    }

    private final ToolRegistry registry;
    private final Map<String, Semaphore> gates = new ConcurrentHashMap<>();

    public SandboxedToolExecutor(ToolRegistry registry) {
        this.registry = registry;
    }

    public Outcome execute(ToolContext ctx, String toolName, JsonNode args) {
        AgentTool tool = registry.find(toolName).orElse(null);
        if (tool == null) {
            return Outcome.failed(Status.NOT_FOUND, "工具 " + toolName + " 不存在");
        }
        ToolSpec.Policy policy = tool.policy();

        // 1. 参数必填校验
        var missing = JsonSchemaBuilder.missingRequired(args, tool.spec().parametersSchema());
        if (!missing.isEmpty()) {
            return Outcome.failed(Status.INVALID_ARGS,
                    "参数缺少必填字段: " + String.join(",", missing));
        }

        // 1.5 参数类型校验：保证工具永远不会收到类型错误的参数
        var typeBad = JsonSchemaBuilder.typeMismatches(args, tool.spec().parametersSchema());
        if (!typeBad.isEmpty()) {
            return Outcome.failed(Status.INVALID_ARGS,
                    "参数类型不符: " + String.join("; ", typeBad));
        }

        // 2. 并发闸门
        Semaphore gate = gates.computeIfAbsent(toolName, k -> new Semaphore(policy.maxConcurrent()));
        boolean acquired = false;
        try {
            acquired = gate.tryAcquire(2, TimeUnit.SECONDS);
            if (!acquired) {
                return Outcome.failed(Status.FAILED, "工具 " + toolName + " 并发已达上限，请稍后告知用户重试");
            }
            // 3. 隔离执行：虚拟线程承载阻塞 IO，主流程限时等待
            var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            try {
                var future = executor.submit(() -> {
                    try {
                        return Outcome.of(tool.execute(ctx, args));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return Outcome.failed(Status.TIMEOUT, "interrupted");
                    } catch (Exception e) {
                        log.warn("[sandbox] tool '{}' threw", toolName, e);
                        return Outcome.failed(Status.FAILED, rootMessage(e));
                    }
                });
                try {
                    return future.get(policy.timeoutMs(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    return Outcome.failed(Status.TIMEOUT, "执行超过 " + policy.timeoutMs() + "ms 上限");
                } finally {
                    executor.shutdown();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Outcome.failed(Status.FAILED, "调度被中断");
            } catch (java.util.concurrent.ExecutionException ee) {
                return Outcome.failed(Status.FAILED, rootMessage(ee.getCause() == null ? ee : ee.getCause()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.failed(Status.FAILED, "闸门等待被中断");
        } finally {
            if (acquired) {
                gate.release();
            }
        }
    }

    /** 统一把失败翻译成回灌模型的观察文本（让模型"知道坏了并体面应对"，而非崩溃）。 */
    public static String observationFor(String toolName, Outcome outcome) {
        if (outcome.ok()) {
            String obs = outcome.result().observation();
            int max = 4000; // 默认截断，具体由 spec 控制——此处兜底
            return obs.length() > max ? obs.substring(0, max) + "…[结果过长已截断]" : obs;
        }
        return switch (outcome.status()) {
            case NOT_FOUND -> "[系统提示] 工具 " + toolName + " 不存在。请改用其他方式回答或如实告知用户暂时无法查询。";
            case INVALID_ARGS -> "[系统提示] 你调用 " + toolName + " 的参数有误：" + outcome.errorDetail()
                    + "。请修正参数后重试一次，或放弃该工具直接作答。";
            case TIMEOUT -> "[系统提示] 工具 " + toolName + " 超时不可用。请基于已有资料回答，"
                    + "若无法回答请如实告知用户该服务暂时繁忙。";
            default -> "[系统提示] 工具 " + toolName + " 执行失败。请基于已有资料回答，"
                    + "不要编造结果；无法回答时告知用户稍后再试。";
        };
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }
}
