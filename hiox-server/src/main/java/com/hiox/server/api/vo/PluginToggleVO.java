package com.hiox.server.api.vo;

/** 插件启停结果 VO。 */
public record PluginToggleVO(String pluginId, boolean enabled) {

    public static PluginToggleVO disabled(String pluginId) {
        return new PluginToggleVO(pluginId, false);
    }

    public static PluginToggleVO enabled(String pluginId) {
        return new PluginToggleVO(pluginId, true);
    }
}
