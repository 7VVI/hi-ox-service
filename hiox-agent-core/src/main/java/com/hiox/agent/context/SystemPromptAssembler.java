package com.hiox.agent.context;

import com.hiox.agent.tool.ToolRegistry;
import com.hiox.model.chat.ToolDeclaration;

import java.util.List;
import java.util.Map;

/**
 * 系统提示词组装器：只产出<b>静态三档</b>，进程内逐字节不变。
 *
 * <pre>
 * ① Constant        产品身份 + 铁律规则   —— 跨会话不变，发版才动（模板 + 部署变量）
 * ② SessionStable   skills 列表 + 应用信息 —— 进程内首次使用时编译并冻结，
 *                                           会话内（乃至进程内）禁止变化
 * ③ MidConversation 延迟工具目录          —— 列出全部延迟工具、注册序恒定，
 *                                        不因 reveal 删减或重排
 * </pre>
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

    private final ToolRegistry tools;
    private final String appName;
    private final String appVersion;
    private final Map<String, String> deploymentVars;

    /** SessionStable 档编译结果：首次使用时冻结，此后同一实例恒定返回。 */
    private volatile String sessionStableCache;
    /** Constant 档编译结果：模板 + 部署变量替换，编译一次后冻结。 */
    private volatile String constantCache;

    public SystemPromptAssembler(ToolRegistry tools) {
        this(tools, "hi-ox-service", "1.0.0", SystemPrompts.DEFAULT_VARS);
    }

    public SystemPromptAssembler(ToolRegistry tools, String appName, String appVersion) {
        this(tools, appName, appVersion, SystemPrompts.DEFAULT_VARS);
    }

    public SystemPromptAssembler(ToolRegistry tools, String appName, String appVersion,
                                 Map<String, String> deploymentVars) {
        this.tools = tools;
        this.appName = appName;
        this.appVersion = appVersion;
        this.deploymentVars = deploymentVars == null ? Map.of() : Map.copyOf(deploymentVars);
    }

    /** 完整系统提示词 = 静态三档。每轮调用结果逐字节相同。 */
    public String assemble() {
        return constantTier() + sessionStableTier() + midConversationTier();
    }

    // ----------------------------------------------------------- 静态区三档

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
     * ② SessionStable：AGENTS.md + skills 列表 + 应用信息。
     * 首次调用编译并冻结（AGENTS.md 只读一次）——会话内禁止变化由此保证。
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
        var sb = new StringBuilder("\n[应用信息] 应用=").append(appName)
                .append("；版本=").append(appVersion).append('\n');

        sb.append("\n[技能目录]（即用工具，调用前核对是否匹配用户意图）\n");
        for (ToolDeclaration d : tools.declarations()) {
            sb.append("- ").append(d.name()).append("：").append(oneLine(d.description(), 80)).append('\n');
        }
        return sb.toString();
    }

    /**
     * ③ MidConversation：延迟工具目录。注册序即展示序，恒定渲染全量列表——
     * 后续某工具被 reveal 后，本档文本一个字节都不会变（reveal 只影响请求的 tools 数组）。
     */
    public String midConversationTier() {
        List<ToolDeclaration> deferred = tools.deferredDeclarations();
        if (deferred.isEmpty()) {
            return "";
        }
        var sb = new StringBuilder("\n[延迟工具目录]（列出的工具需用户/场景触发加载后方可调用；"
                + "目录恒定，不因加载而删减或重排）\n");
        for (ToolDeclaration d : deferred) {
            sb.append("- ").append(d.name()).append("：").append(oneLine(d.description(), 80)).append('\n');
        }
        return sb.toString();
    }

    /**
     * 无法回答 / 用户要求人工时的话术：如实说明并引导拨打部署配置的服务热线
     * （{{服务热线}} 按部署变量替换）。一期不接入人工坐席，不做"转接"承诺。
     */
    public String transferHumanCanned() {
        return substituteVars(SystemPrompts.TRANSFER_CANNED_TEMPLATE);
    }

    // ----------------------------------------------------------- internals

    private static String oneLine(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}