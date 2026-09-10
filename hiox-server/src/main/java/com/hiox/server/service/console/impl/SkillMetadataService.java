package com.hiox.server.service.console.impl;

import com.hiox.agent.skill.Skill;
import com.hiox.agent.skill.SkillRegistry;
import com.hiox.agent.skill.SkillStatus;
import com.hiox.common.Ids;
import com.hiox.storage.mysql.entity.SkillEntity;
import com.hiox.storage.mysql.mapper.SkillMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * SKILL 元信息管理（可观测/可管理的状态层）：
 * <ul>
 *   <li><b>事实源分工</b>：磁盘 skills-dir 是内容事实源（SKILL.md 正文与细则文件）；
 *       sys_skill 是管理态事实源（启停 enabled + 描述/正文快照/审计），两者按 name 对齐；</li>
 *   <li><b>同步</b>：进程启动与技能增删改后 {@link #syncFromRegistry()} 幂等 upsert——
 *       磁盘新增 → 插入（默认启用）；已存在 → 只刷新描述/目录/正文快照/文件数，
 *       <b>不动 enabled</b>（后台停用状态不会被重扫重置）；磁盘已删除 → 清元信息行；</li>
 *   <li><b>启停生效</b>：内存缓存 {@code enabledByName} 以 {@link SkillStatus} 绑定进
 *       {@link SkillRegistry}——新会话目录过滤禁用项；老会话已快照目录不变，
 *       模型触发时由引擎侧跳过加载（不阻断回合）。</li>
 * </ul>
 */
@Service
public class SkillMetadataService {

    private static final Logger log = LoggerFactory.getLogger(SkillMetadataService.class);

    private final SkillRegistry registry;
    private final SkillMapper mapper;
    /** 启停内存缓存（name → enabled）：每次同步/切换后整体替换，读路径无锁。 */
    private final Map<String, Boolean> enabledByName = new ConcurrentHashMap<>();

    public SkillMetadataService(SkillRegistry registry, SkillMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** 启动即同步磁盘技能目录并绑定启停查询（DB 不可用时保持全启用，不影响对话）。 */
    @PostConstruct
    void init() {
        try {
            syncFromRegistry();
            registry.bindStatus(this::isEnabled);
        } catch (Exception e) {
            log.warn("[skills] 启动同步失败，技能按全启用运行: {}", e.toString());
        }
    }

    /** 按 name 查启停（缓存未命中视为启用）。 */
    public boolean isEnabled(String name) {
        return enabledByName.getOrDefault(name, Boolean.TRUE);
    }

    /** 全部元信息（按名称升序；DB 不可用返回空表，由调用方降级为磁盘视图）。 */
    public List<SkillEntity> all() {
        try {
            return mapper.selectAll();
        } catch (Exception dbDown) {
            log.warn("[skills] 元信息查询失败: {}", dbDown.toString());
            return List.of();
        }
    }

    /**
     * 磁盘目录 → DB 元信息同步（幂等）：新增插入、存量刷新磁盘侧字段、失联清理。
     * 变更后重建启停缓存并重新绑定（热生效，无需重启）。
     */
    public synchronized void syncFromRegistry() {
        List<Skill> disk = registry.all();
        Set<String> onDisk = disk.stream().map(Skill::name).collect(java.util.stream.Collectors.toSet());

        List<SkillEntity> existing = all();
        Map<String, SkillEntity> byName = new LinkedHashMap<>();
        existing.forEach(e -> byName.put(e.getName(), e));

        for (Skill s : disk) {
            int fileCount = countFiles(s.baseDir());
            SkillEntity row = byName.get(s.name());
            if (row == null) {
                var created = new SkillEntity();
                created.setSkillId(Ids.id("sk"));
                created.setName(s.name());
                created.setDescription(s.description());
                created.setDirName(dirName(s));
                created.setPrompt(s.body());
                created.setFileCount(fileCount);
                created.setEnabled(true); // 新技能默认启用
                mapper.insert(created);
                log.info("[skills] 元信息新增: {}", s.name());
            } else {
                var updated = new SkillEntity();
                updated.setName(s.name());
                updated.setDescription(s.description());
                updated.setDirName(dirName(s));
                updated.setPrompt(s.body());
                updated.setFileCount(fileCount);
                mapper.syncFromDisk(updated); // 不动 enabled
            }
        }
        List<String> removed = existing.stream().map(SkillEntity::getName)
                .filter(n -> !onDisk.contains(n)).toList();
        if (!removed.isEmpty()) {
            mapper.deleteByNames(removed);
            log.info("[skills] 元信息清理（技能目录已移除）: {}", removed);
        }
        refreshCache();
        registry.bindStatus(this::isEnabled);
    }

    /** 后台启停：写 DB → 刷缓存（新会话目录立即过滤；老会话触发时引擎侧跳过）。 */
    public boolean setEnabled(String name, boolean enabled) {
        SkillEntity row = mapper.selectByName(name);
        if (row == null) {
            return false;
        }
        mapper.updateEnabled(name, enabled);
        refreshCache();
        log.info("[skills] '{}' 已{}（新会话目录已过滤；老会话触发时跳过加载）",
                name, enabled ? "启用" : "停用");
        return true;
    }

    // ------------------------------------------------------------- helpers

    private void refreshCache() {
        enabledByName.clear();
        try {
            for (SkillEntity e : mapper.selectAll()) {
                enabledByName.put(e.getName(), e.getEnabled() == null || e.getEnabled());
            }
        } catch (Exception dbDown) {
            log.warn("[skills] 启停缓存刷新失败，按全启用: {}", dbDown.toString());
        }
    }

    private static String dirName(Skill s) {
        return s.baseDir() == null ? "" : s.baseDir().getFileName().toString();
    }

    private static int countFiles(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> list = Files.list(dir)) {
            return (int) new ArrayList<>(list.filter(Files::isRegularFile).toList()).size();
        } catch (IOException e) {
            return 0;
        }
    }
}
