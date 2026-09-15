package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.SkillDetailVO;
import com.hiox.server.api.vo.SkillRowVO;
import com.hiox.server.api.vo.SkillSaveReqVO;
import com.hiox.server.service.console.SkillAdminService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * SKILL 中心接口：列表 / 详情 / 新建编辑 / 删除（变更即时热重载，无需重启）。
 */
@RestController
@RequestMapping("/admin/api/skills")
public class SkillAdminController {

    private final SkillAdminService skillService;

    public SkillAdminController(SkillAdminService skillService) {
        this.skillService = skillService;
    }

    @GetMapping
    public Result<List<SkillRowVO>> list() {
        return ResponseHelper.ok(skillService.list());
    }

    @GetMapping("/{name}")
    public Result<SkillDetailVO> detail(@PathVariable String name) {
        SkillDetailVO d = skillService.detail(name);
        if (d == null) {
            throw new ConsoleException("技能不存在：" + name, 404);
        }
        return ResponseHelper.ok(d);
    }

    @PostMapping
    public Result<Void> save(@RequestBody SkillSaveReqVO req) {
        skillService.save(req);
        return ResponseHelper.ok();
    }

    /** 启停切换：禁用后新会话技能目录立即过滤；老会话已快照目录不变，触发时引擎层跳过加载。 */
    @PostMapping("/{name}/enabled")
    public Result<com.hiox.server.api.vo.SkillToggleVO> setEnabled(@PathVariable String name,
                                                   @RequestParam(defaultValue = "true") boolean enabled) {
        if (!skillService.setEnabled(name, enabled)) {
            throw new com.hiox.server.api.common.ConsoleException("技能不存在：" + name, 404);
        }
        return ResponseHelper.ok(new com.hiox.server.api.vo.SkillToggleVO(name, enabled));
    }

    /** ZIP 压缩包上传创建（包内需含 SKILL.md，技能名取 frontmatter name）。 */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<com.hiox.server.api.vo.SkillUploadVO> upload(@RequestPart("file") MultipartFile file) {
        String name = skillService.upload(file);
        return ResponseHelper.ok(new com.hiox.server.api.vo.SkillUploadVO(name));
    }

    @DeleteMapping("/{name}")
    public Result<Void> delete(@PathVariable String name) {
        skillService.delete(name);
        return ResponseHelper.ok();
    }
}