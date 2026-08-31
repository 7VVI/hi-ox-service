package com.hiox.agent.kernel;

import com.hiox.common.spi.Capability;
import com.hiox.common.spi.ExtensionPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 扩展点注册表（借鉴 deepseek-harness 的插件内核，但完全自研、零依赖）。
 * 内核只通过本表获取能力实现；新增供应商/工具/检索器对既有代码零修改。
 */
public final class ExtensionRegistry {

    private static final Logger log = LoggerFactory.getLogger(ExtensionRegistry.class);

    private record Entry(Object instance, Class<? extends ExtensionPoint> ep,
                         int priority, String channel, String pluginId) {
    }

    private final Map<Class<?>, List<Entry>> byExtensionPoint = new ConcurrentHashMap<>();
    private final Set<String> disabledPluginIds = ConcurrentHashMap.newKeySet();

    /**
     * 注册一个 Spring Bean 或手动构造的实例。
     * 没有 @Capability 注解的实例被忽略（便于把整个容器扫一遍）。
     *
     * @return 该实例注册到的扩展点列表（调试/运维展示用）
     */
    public synchronized List<Class<? extends ExtensionPoint>> register(Object bean) {
        Capability cap = bean.getClass().getAnnotation(Capability.class);
        List<Class<? extends ExtensionPoint>> registered = new ArrayList<>();
        if (cap == null || cap.value().length == 0) {
            return registered;
        }
        String pluginId = bean.getClass().getName();
        for (Class<? extends ExtensionPoint> ep : cap.value()) {
            byExtensionPoint.computeIfAbsent(ep, k -> new ArrayList<>())
                    .add(new Entry(bean, ep, cap.priority(), cap.channel(), pluginId));
            registered.add(ep);
        }
        log.info("[registry] {} registered as {}", pluginId,
                registered.stream().map(Class::getSimpleName).toList());
        return registered;
    }

    /** 手动注册（无注解的动态实例，如由配置构建的 FailoverChain）。 */
    public synchronized <T extends ExtensionPoint> void registerExplicit(
            T instance, Class<T> ep, int priority, String channel, String pluginId) {
        byExtensionPoint.computeIfAbsent(ep, k -> new ArrayList<>())
                .add(new Entry(instance, ep, priority, channel, pluginId));
        log.info("[registry] {} explicitly registered as {}", pluginId, ep.getSimpleName());
    }

    /** 按 priority 升序返回该渠道生效的全部实现。channel 传 "*" 匹配所有渠道的插件。 */
    public <T extends ExtensionPoint> List<T> all(Class<T> ep, String channel) {
        return byExtensionPoint.getOrDefault(ep, List.of()).stream()
                .filter(e -> !disabledPluginIds.contains(e.pluginId()))
                .filter(e -> "*".equals(e.channel()) || "*".equals(channel) || e.channel().equals(channel))
                .sorted(Comparator.comparingInt(Entry::priority))
                .map(e -> ep.cast(e.instance()))
                .toList();
    }

    public <T extends ExtensionPoint> List<T> all(Class<T> ep) {
        return all(ep, "*");
    }

    public <T extends ExtensionPoint> Optional<T> first(Class<T> ep, String channel) {
        List<T> l = all(ep, channel);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public boolean disable(String pluginIdOrSimple) {
        return matchAndRun(pluginIdOrSimple, disabledPluginIds::add);
    }

    public boolean enable(String pluginIdOrSimple) {
        return matchAndRun(pluginIdOrSimple, disabledPluginIds::remove);
    }

    private boolean matchAndRun(String key, java.util.function.Consumer<String> action) {
        List<String> hits = allKnownPluginIds().stream()
                .filter(id -> id.equals(key) || id.endsWith("." + key))
                .toList();
        if (hits.isEmpty()) {
            return false;
        }
        hits.forEach(action);
        return true;
    }

    private List<String> allKnownPluginIds() {
        return byExtensionPoint.values().stream()
                .flatMap(List::stream)
                .map(Entry::pluginId)
                .distinct()
                .toList();
    }

    /** 运维快照。 */
    public synchronized List<PluginSnapshot> snapshot() {
        return byExtensionPoint.values().stream()
                .flatMap(List::stream)
                .map(e -> new PluginSnapshot(e.pluginId(), e.ep().getSimpleName(),
                        e.priority(), e.channel(), !disabledPluginIds.contains(e.pluginId())))
                .distinct()
                .sorted(Comparator.comparing(PluginSnapshot::pluginId))
                .toList();
    }

    public record PluginSnapshot(String pluginId, String extensionPoint, int priority,
                                 String channel, boolean enabled) {
    }
}
