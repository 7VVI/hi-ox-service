package com.hiox.server.service.console;

import com.hiox.server.api.vo.SkillDetailVO;
import com.hiox.server.api.vo.SkillRowVO;
import com.hiox.server.api.vo.SkillSaveReqVO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** SKILL 中心管理服务：列表 / 详情 / 新建编辑 / ZIP 上传 / 删除，变更后热重载注册表。 */
public interface SkillAdminService {

    /** 全部技能（注册序即目录序）。 */
    List<SkillRowVO> list();

    /** SKILL.md 原文 + 目录文件清单；不存在返回 null。 */
    SkillDetailVO detail(String name);

    /** 新建或编辑（name 为技能目录名；不存在则建目录，存在则覆盖 SKILL.md）。 */
    void save(SkillSaveReqVO req);

    /**
     * ZIP 压缩包上传创建（覆盖同名技能）：包内根目录或唯一顶层目录需包含 SKILL.md，
     * 技能名取 frontmatter 的 name；解压做了路径穿越防护。
     *
     * @return 技能名
     */
    String upload(MultipartFile file);

    /** 删除技能目录（递归）；不存在抛 404 语义异常。 */
    void delete(String name);

    /** 启停切换（禁用后：新会话技能目录过滤；老会话触发时引擎层跳过加载）。 */
    boolean setEnabled(String name, boolean enabled);
}