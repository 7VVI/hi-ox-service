package com.hiox.agent.loop;

import com.hiox.agent.skill.SkillRegistry;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * skill 工具的引擎侧处理（单一职责）：技能正文以伪装 user 消息追加进上下文
 * （随 {@code TurnContext#injectedContents} 持久化，重放停在原位），
 * 工具结果只回"正在启动"占位符——正文不占 tool result。
 */
final class SkillLoadHandler {

    private static final Logger log = LoggerFactory.getLogger(SkillLoadHandler.class);

    private final SkillRegistry skills;

    SkillLoadHandler(SkillRegistry skills) {
        this.skills = skills;
    }

    /** @return 回灌给模型的工具观察文本（占位符或错误提示） */
    String load(TurnContext t, String argsJson) {
        String name = "";
        try {
            name = Json.MAPPER.readTree(argsJson == null || argsJson.isBlank()
                    ? "{}" : argsJson).path("name").asText("");
        } catch (Exception e) {
            log.warn("[skill] 参数解析失败: {}", e.toString());
        }
        String content = skills.contentMessage(name);
        if (content == null) {
            return "[skill] 没有名为 '" + name + "' 的技能。请核对可用技能目录中的名称后再试。";
        }
        var contentMsg = ChatMessage.user(content);
        t.convo.append(contentMsg);
        t.injectedContents.add(contentMsg);
        log.info("[skill] '{}' loaded into context", name);
        return "正在启动 Skill: " + name;
    }
}
