package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.ConsoleOverviewVO;

/** 控制台概览服务。 */
public interface ConsoleOverviewService {

    /** 会话/FAQ/知识库规模汇总（依赖不可用时字段为 -1/false，不抛错）。 */
    ConsoleOverviewVO overview();
}
