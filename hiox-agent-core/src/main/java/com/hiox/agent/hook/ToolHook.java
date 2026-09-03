package com.hiox.agent.hook;

import com.hiox.common.spi.ExtensionPoint;

/**
 * 工具执行前后扩展点（借鉴 Claude Code 的 PreToolUse / PostToolUse）。
 *
 * <p>生效范围：经沙箱执行的常规工具；ask_clarify / transfer_human 属回合控制流，
 * 不经过本 Hook。编排按 {@code @Capability} priority 升序；任一 before 拦截即跳过沙箱执行，
 * 拦截说明文本作为观察结果回灌给模型（不产生 ToolStatus 事件）。Hook 自身抛异常视为放行/原样，
 * 不允许拖垮回合（无崩溃原则）。</p>
 */
public interface ToolHook extends ExtensionPoint {

    String name();

    /** 是否作用于该工具；默认全部生效。 */
    default boolean matches(String toolName) {
        return true;
    }

    /**
     * 工具执行前。
     *
     * @return {@link Before#proceed()} 放行；{@link Before#proceedWithArgs} 以改写后的参数执行；
     *         {@link Before#deny} 拦截本次调用
     */
    default Before beforeTool(ToolCall call) {
        return Before.proceed();
    }

    /**
     * 工具执行后：对回灌模型的观察文本做后处理（审计/脱敏/追加提示）。
     *
     * @param observation 沙箱执行产出的观察文本
     * @return 替换后的观察文本（原样返回即不修改）
     */
    default String afterTool(ToolCall call, String observation) {
        return observation;
    }

    /** 一次工具调用的最小上下文。 */
    record ToolCall(String sessionId, String turnId, String toolName, String argsJson) {
    }

    /** before 阶段裁决。 */
    record Before(boolean denied, String denialObservation, String rewrittenArgsJson) {

        public static Before proceed() {
            return new Before(false, null, null);
        }

        /** 放行但替换执行参数（须为合法 JSON 串）。 */
        public static Before proceedWithArgs(String rewrittenArgsJson) {
            return new Before(false, null, rewrittenArgsJson);
        }

        /** 拦截本次调用：不执行沙箱，denialObservation 作为观察文本回灌模型。 */
        public static Before deny(String denialObservation) {
            return new Before(true, denialObservation, null);
        }
    }
}