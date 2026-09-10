package com.hiox.agent.skill;

/**
 * 技能启停状态查询 SPI（由 server 侧以后台「SKILL 管理」为准实现，可热更新）。
 * 语义：
 * <ul>
 *   <li><b>新会话</b>：{@link SkillRegistry#listing()} 过滤禁用技能——目录里看不到，模型不会触发；</li>
 *   <li><b>老会话</b>：技能目录在会话首轮已快照固定，若模型仍触发已禁用技能，
 *       Agent 层在加载处跳过（{@link SkillRegistry#contentMessage} 返回 null），
 *       仅回一条说明观察，主流程与其它工具不受影响。</li>
 * </ul>
 */
@FunctionalInterface
public interface SkillStatus {

    /** 允许加载/展示。 */
    boolean enabled(String skillName);

    /** 默认全启用（未接入后台管理时）。 */
    SkillStatus ALL_ENABLED = name -> true;
}
