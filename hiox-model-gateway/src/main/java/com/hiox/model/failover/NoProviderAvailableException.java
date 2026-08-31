package com.hiox.model.failover;

import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;

/**
 * 兜底链上所有成员均不可用（熔断开启或鉴权失败）。
 * 引擎收到此错误后走静态应答器，而不是让回合悬挂。
 */
public final class NoProviderAvailableException extends HioxException {

    public NoProviderAvailableException(String detail) {
        super(ErrorCode.MODEL_ALL_CIRCUITS_OPEN, detail);
    }
}
