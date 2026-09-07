package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.FaqDeleteReqVO;
import com.hiox.storage.mysql.vo.FaqListVO;
import com.hiox.storage.mysql.vo.FaqSaveReqVO;

/** FAQ 管理服务。 */
public interface ConsoleFaqService {

    /** 列表（Milvus 标量过滤；不可用时 available=false）。 */
    FaqListVO list(String query, int limit);

    /** 新增/编辑（manual 来源幂等覆盖）。 */
    void save(FaqSaveReqVO req);

    /** 删除（source+question 精确匹配）。 */
    void delete(FaqDeleteReqVO req);
}
