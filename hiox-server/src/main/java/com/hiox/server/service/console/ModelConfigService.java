package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.ModelConfigSaveReqVO;
import com.hiox.storage.mysql.vo.ModelConfigVO;
import com.hiox.storage.mysql.vo.ModelReloadVO;
import com.hiox.storage.mysql.vo.ModelTestVO;

import java.util.List;

/**
 * 模型管理服务：对话模型（兜底链）、向量模型与重排模型的持久化配置 + 热生效。
 *
 * <p>配置优先级：数据库（后台管理，启用状态）&gt; yml 兜底 &gt; fake 演示模型。
 * 保存/删除/启停后自动重建对应客户端链并原子热替换，无需重启。</p>
 */
public interface ModelConfigService {

    /** 对话模型列表（兜底链顺序；apiKey 打码）。 */
    List<ModelConfigVO> listChat();

    /** 向量模型列表（通常 0~1 条；apiKey 打码）。 */
    List<ModelConfigVO> listEmbed();

    /** 重排模型列表（0~1 条生效；apiKey 打码）。 */
    List<ModelConfigVO> listRerank();

    /** 保存对话模型配置（insert 或 update）并热重载兜底链。 */
    ModelReloadVO saveChat(ModelConfigSaveReqVO req);

    /** 保存向量模型配置并热替换客户端。 */
    ModelReloadVO saveEmbed(ModelConfigSaveReqVO req);

    /** 保存重排模型配置并热替换客户端。 */
    ModelReloadVO saveRerank(ModelConfigSaveReqVO req);

    /** 删除配置并热重载。 */
    ModelReloadVO delete(String id);

    /** 启停切换并热重载。 */
    ModelReloadVO setEnabled(String id, boolean enabled);

    /**
     * 连通性测试：按该条配置真实发起一次最小请求（对话模型=极短生成；向量模型=短文本向量化；
     * 重排模型=两文档重排），返回耗时与失败原因。测试不依赖启用状态，也不影响在线链路。
     */
    ModelTestVO test(String id);
}
