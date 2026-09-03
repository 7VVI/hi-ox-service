package com.hiox.agent.context;

import com.hiox.agent.tool.ToolRegistry;
import com.hiox.model.chat.ToolDeclaration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 系统提示词组装器：只产出<b>静态三档</b>，进程内逐字节不变。
 *
 * <pre>
 * ① Constant        产品身份 + 固定规则   —— 跨会话不变，发版才动（编译期常量）
 * ② SessionStable   AGENTS.md + skills 列表 + 应用信息
 *                   —— 进程内首次使用时编译并冻结，会话内（乃至进程内）禁止变化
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

    /** AGENTS.md 默认查找路径（工作目录）；不存在则该小节整体缺席。 */
    private static final String DEFAULT_AGENTS_MD = "AGENTS.md";

    private final ToolRegistry tools;
    private final Path agentsMdPath;
    private final String appName;
    private final String appVersion;

    /** SessionStable 档编译结果：首次使用时冻结，此后同一实例恒定返回。 */
    private volatile String sessionStableCache;

    public SystemPromptAssembler(ToolRegistry tools) {
        this(tools, Path.of(DEFAULT_AGENTS_MD), "hi-ox-service", "dev");
    }

    public SystemPromptAssembler(ToolRegistry tools, Path agentsMdPath, String appName, String appVersion) {
        this.tools = tools;
        this.agentsMdPath = agentsMdPath;
        this.appName = appName;
        this.appVersion = appVersion;
    }

    /** 完整系统提示词 = 静态三档。每轮调用结果逐字节相同。 */
    public String assemble() {
        return constantTier() + sessionStableTier() + midConversationTier();
    }

    // ----------------------------------------------------------- 静态区三档

    /** ① Constant：产品身份 + 固定规则。编译期常量，只有发版才会改变。 */
    public String constantTier() {
        return SystemPrompts.IDENTITY + "\n" + SystemPrompts.ANTI_HALLUCINATION_RULES;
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

        String agents = loadAgentsMd();
        if (!agents.isBlank()) {
            sb.append("\n[AGENTS.md]（团队约定，优先级高于默认行为）\n").append(agents).append('\n');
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

    // ----------------------------------------------------------- internals

    /** AGENTS.md 只在冻结时读取一次；缺失/不可读视为空（小节缺席），不构成故障。 */
    private String loadAgentsMd() {
        try {
            if (!Files.isReadable(agentsMdPath)) {
                return "";
            }
            String content = Files.readString(agentsMdPath).strip();
            return content.length() > 4000 ? content.substring(0, 4000) + "…[截断]" : content;
        } catch (Exception e) {
            return "";
        }
    }

    private static String oneLine(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}