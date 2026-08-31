package com.hiox.agent.finalize;

import com.hiox.agent.dto.Attachment;

import java.util.Optional;

/**
 * 占位符解析器扩展点：把模型文本中的【产品:P102】【文档:D55】等标记
 * 解析成经白名单校验的附件。新增资源类型=新增一个实现，对引擎零修改。
 */
public interface PlaceholderResolver extends com.hiox.common.spi.ExtensionPoint {

    /** 标记前缀："产品" / "文档" / "图片" / "链接"。 */
    String prefix();

    /**
     * @param id 标记内的资源编号（如 P102、D55）
     * @return 校验通过则返回完整附件；资源不存在返回 empty（该占位符被剔除，防幻觉）
     */
    Optional<Attachment> resolve(String id);
}
