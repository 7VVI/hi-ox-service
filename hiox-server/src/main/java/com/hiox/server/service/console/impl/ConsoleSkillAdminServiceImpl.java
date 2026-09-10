package com.hiox.server.service.console.impl;

import com.hiox.agent.skill.Skill;
import com.hiox.agent.skill.SkillRegistry;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.SkillDetailVO;
import com.hiox.server.api.vo.SkillRowVO;
import com.hiox.server.api.vo.SkillSaveReqVO;
import com.hiox.server.service.console.SkillAdminService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * SKILL 中心管理实现：skills-dir 下的技能目录做增删改查，
 * 写盘后调用 {@link SkillRegistry#reload()} 热重载，无需重启服务。
 */
@Service
public class ConsoleSkillAdminServiceImpl implements SkillAdminService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleSkillAdminServiceImpl.class);

    private final SkillRegistry registry;
    private final SkillMetadataService metadata;

    public ConsoleSkillAdminServiceImpl(SkillRegistry registry, SkillMetadataService metadata) {
        this.registry = registry;
        this.metadata = metadata;
    }

    @Override
    public List<SkillRowVO> list() {
        Map<String, com.hiox.storage.mysql.entity.SkillEntity> metaByName = new LinkedHashMap<>();
        metadata.all().forEach(e -> metaByName.put(e.getName(), e));
        return registry.all().stream().map(s -> {
            var meta = metaByName.get(s.name());
            long files = meta != null && meta.getFileCount() != null ? meta.getFileCount() : fileCount(s);
            boolean enabled = meta == null || meta.getEnabled() == null || meta.getEnabled();
            return new SkillRowVO(s.name(), s.description(), files, dirName(s), enabled);
        }).toList();
    }

    @Override
    public boolean setEnabled(String name, boolean enabled) {
        return metadata.setEnabled(name, enabled);
    }

    @Override
    public SkillDetailVO detail(String name) {
        Skill s = registry.find(name);
        if (s == null) {
            return null;
        }
        String raw;
        try {
            raw = Files.readString(s.baseDir().resolve("SKILL.md"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ConsoleException("读取 SKILL.md 失败：" + e.getMessage(), 500);
        }
        List<SkillDetailVO.SkillFileVO> files;
        try (Stream<Path> list = Files.list(s.baseDir())) {
            files = list.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .map(p -> {
                        long size = 0;
                        try {
                            size = Files.size(p);
                        } catch (IOException ignored) {
                            // 文件不存在按 0 展示
                        }
                        return new SkillDetailVO.SkillFileVO(p.getFileName().toString(), size);
                    })
                    .toList();
        } catch (IOException e) {
            throw new ConsoleException("扫描技能目录失败：" + e.getMessage(), 500);
        }
        return new SkillDetailVO(s.name(), s.description(), raw, files, registry.isEnabled(s.name()));
    }

    @Override
    public void save(SkillSaveReqVO req) {
        String name = req == null ? "" : nz(req.name());
        String description = req == null ? "" : nz(req.description());
        String body = req == null ? "" : (req.body() == null ? "" : req.body());
        if (!name.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new ConsoleException("名称仅支持字母/数字/下划线/中划线，1~64 位", 400);
        }
        if (description.isEmpty()) {
            throw new ConsoleException("描述必填", 400);
        }
        Path root = registry.baseDir();
        if (root == null) {
            throw new ConsoleException("未配置 skills-dir，无法管理 SKILL", 503);
        }
        Path dir = root.resolve(name);
        try {
            Files.createDirectories(dir);
            // frontmatter（name/description）+ 正文；SKILL.md 解析器按此格式读取
            String md = "---\nname: " + name + "\ndescription: " + description
                    + "\n---\n\n" + body.strip() + "\n";
            Files.writeString(dir.resolve("SKILL.md"), md, StandardCharsets.UTF_8);
            registry.reload();
            metadata.syncFromRegistry(); // 磁盘新增/改动 → 元信息同步（enabled 保留管理态）
            log.info("[skills-admin] saved '{}' at {}", name, dir);
        } catch (IOException e) {
            throw new ConsoleException("写入 SKILL.md 失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public String upload(MultipartFile file) {
        String filename = file == null ? "" : (file.getOriginalFilename() == null ? "" : file.getOriginalFilename());
        if (!filename.toLowerCase().endsWith(".zip")) {
            throw new ConsoleException("仅支持 .zip 压缩包", 400);
        }
        if (file.getSize() > 20L * 1024 * 1024) {
            throw new ConsoleException("压缩包不能超过 20MB", 400);
        }
        Path root = registry.baseDir();
        if (root == null) {
            throw new ConsoleException("未配置 skills-dir，无法管理 SKILL", 503);
        }
        Path tmp;
        try {
            tmp = Files.createTempDirectory("skill-upload-");
        } catch (IOException e) {
            throw new ConsoleException("创建临时目录失败", 500);
        }
        try {
            // 1. 安全解压：拒绝绝对路径与 ../ 穿越
            try (ZipInputStream zis = new ZipInputStream(file.getInputStream())) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    Path target = tmp.resolve(entry.getName()).normalize();
                    if (!target.startsWith(tmp)) {
                        throw new ConsoleException("压缩包包含非法路径：" + entry.getName(), 400);
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                        continue;
                    }
                    Files.createDirectories(target.getParent());
                    Files.copy(zis, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            // 2. 定位 SKILL.md：根目录，或唯一顶层目录下
            Path skillRoot = tmp;
            Path md = tmp.resolve("SKILL.md");
            if (!Files.isRegularFile(md)) {
                try (Stream<Path> tops = Files.list(tmp)) {
                    List<Path> dirs = tops.filter(Files::isDirectory).toList();
                    if (dirs.size() == 1 && Files.isRegularFile(dirs.get(0).resolve("SKILL.md"))) {
                        skillRoot = dirs.get(0);
                    } else {
                        throw new ConsoleException("压缩包内需包含 SKILL.md（根目录或唯一顶层目录下）", 400);
                    }
                }
            }
            md = skillRoot.resolve("SKILL.md");
            // 3. frontmatter 取技能名（注册表重载后做权威解析）
            String name = parseFrontmatterName(Files.readString(md, StandardCharsets.UTF_8));
            if (!name.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new ConsoleException("SKILL.md frontmatter 的 name 缺失或非法（字母/数字/下划线/中划线 1~64 位）", 400);
            }
            // 4. 覆盖式落盘（同名技能先删旧目录）→ 热重载 → 校验解析成功
            Path target = root.resolve(name);
            if (Files.exists(target)) {
                deleteRecursively(target);
            }
            Files.createDirectories(root);
            Files.move(skillRoot, target);
            registry.reload();
            if (registry.find(name) == null) {
                deleteRecursively(target);
                throw new ConsoleException("SKILL 解析失败：frontmatter 或正文格式不正确", 400);
            }
            metadata.syncFromRegistry();
            log.info("[skills-admin] uploaded '{}' ({})", name, filename);
            return name;
        } catch (ConsoleException e) {
            throw e;
        } catch (Exception e) {
            throw new ConsoleException("ZIP 导入失败：" + e.getMessage(), 500);
        } finally {
            deleteRecursively(tmp);
        }
    }

    @Override
    public void delete(String name) {
        Skill s = registry.find(name);
        if (s == null) {
            throw new ConsoleException("技能不存在：" + name, 404);
        }
        deleteRecursively(s.baseDir());
        registry.reload();
        metadata.syncFromRegistry(); // 技能目录移除 → 元信息随之清理
        log.info("[skills-admin] deleted '{}' at {}", name, s.baseDir());
    }

    /** 递归删除目录（尽力而为，单个失败仅告警）。 */
    private void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("[skills-admin] 删除失败 {}: {}", p, e.toString());
                }
            });
        } catch (IOException e) {
            log.warn("[skills-admin] 遍历删除失败 {}: {}", dir, e.toString());
        }
    }

    /** 取 SKILL.md frontmatter 的 name 字段（--- 之间的 name: 行）。 */
    private static String parseFrontmatterName(String raw) {
        String[] lines = raw.split("\\R");
        if (lines.length < 2 || !lines[0].trim().equals("---")) {
            return "";
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.equals("---")) {
                break;
            }
            if (line.startsWith("name:")) {
                return line.substring("name:".length()).trim();
            }
        }
        return "";
    }

    private long fileCount(Skill s) {
        try (Stream<Path> list = Files.list(s.baseDir())) {
            return list.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private String dirName(Skill s) {
        Path fn = s.baseDir().getFileName();
        return fn == null ? "" : fn.toString();
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}