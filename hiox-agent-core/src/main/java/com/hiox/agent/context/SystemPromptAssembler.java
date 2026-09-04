package com.hiox.agent.context;

import java.util.Map;

/**
 * 系统提示词组装器：只产出<b>静态区</b>，进程内逐字节不变。
 *
 * <pre>
 * ① Constant       产品身份 + 铁律规则 —— 跨会话不变，发版才动（模板 + 部署变量）
 * ② SessionStable  应用信息            —— 进程内首次使用时编译并冻结，
 *                                      会话内（乃至进程内）禁止变化
 * </pre>
 *
 * <p>工具清单不进入提示词：模型通过请求的 tools 参数感知工具（名称/描述/参数齐全），
 * 提示词里重复罗列只浪费 token。</p>
 *
 * <p>每轮可变内容（槽位/摘要/证据/当前问题）<b>绝不</b>进入 system 消息——
 * system 是消息数组第一条，任何变化都会使整条前缀的 KV cache 失效。
 * 动态内容由 {@link ContextAssembler} 以"伪装 user 消息 + XML 包裹"的形态
 * <b>追加</b>到消息尾部（append-only），见其类注释的消息布局。</p>
 */
public final class SystemPromptAssembler {

    /** 部署变量占位符：模板中的 {{key}}。 */
    private static final java.util.regex.Pattern VAR_PATTERN =
            java.util.regex.Pattern.compile("\\{\\{([^{}]+)}}");

    private final String appName;
    private final String appVersion;
    private final Map<String, String> deploymentVars;

    /** Constant 档编译结果：模板 + 部署变量替换，编译一次后冻结。 */
    private volatile String constantCache;
    /** SessionStable 档编译结果：首次使用时冻结，此后同一实例恒定返回。 */
    private volatile String sessionStableCache;

    public SystemPromptAssembler() {
        this("hi-ox-service", "1.0.0", SystemPrompts.DEFAULT_VARS);
    }

    public SystemPromptAssembler(String appName, String appVersion) {
        this(appName, appVersion, SystemPrompts.DEFAULT_VARS);
    }

    public SystemPromptAssembler(String appName, String appVersion,
                                 Map<String, String> deploymentVars) {
        this.appName = appName;
        this.appVersion = appVersion;
        this.deploymentVars = deploymentVars == null ? Map.of() : Map.copyOf(deploymentVars);
    }

    /** 完整系统提示词 = 静态两档。每轮调用结果逐字节相同。 */
    public String assemble() {
        return constantTier() + sessionStableTier();
    }

    // ----------------------------------------------------------- 静态区

    /**
     * ① Constant：产品身份 + 铁律规则。模板 + 部署变量编译一次后冻结，
     * 只有发版（或变更部署变量并重启）才会改变。
     */
    public String constantTier() {
        String cached = constantCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (constantCache == null) {
                constantCache = substituteVars(SystemPrompts.IDENTITY_TEMPLATE);
            }
            return constantCache;
        }
    }

    /** {{key}} → 部署变量值；未配置的变量保留原样（让缺失在提示词里可见）。 */
    private String substituteVars(String template) {
        var matcher = VAR_PATTERN.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1).strip();
            String value = deploymentVars.get(key);
            matcher.appendReplacement(out,
                    java.util.regex.Matcher.quoteReplacement(value == null ? matcher.group() : value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * ② SessionStable：应用信息。首次调用编译并冻结——
     * 会话内禁止变化由此保证。
     */
    public String sessionStableTier() {
        String cached = sessionStableCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (sessionStableCache == null) {
                sessionStableCache = compileSessionStable();
            }
            return sessionStableCache;
        }
    }

    private String compileSessionStable() {
        return new StringBuilder("\n[应用信息] 应用=").append(appName)
                .append("；版本=").append(appVersion).append('\n').toString();
    }

    /**
     * 无法回答 / 用户要求人工时的话术：如实说明并引导拨打部署配置的服务热线
     * （{{服务热线}} 按部署变量替换）。一期不接入人工坐席，不做"转接"承诺。
     */
    public String transferHumanCanned() {
        return substituteVars(SystemPrompts.TRANSFER_CANNED_TEMPLATE);
    }
}
