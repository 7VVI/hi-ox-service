package com.hiox.common.response;

import java.io.Serializable;
import java.util.Collections;
import java.util.List;

/**
 * 通用分页结果（对齐 hmoob-mini PageResult）。
 *
 * @param total   总记录数
 * @param records 当前页记录
 */
public record PageResult<T>(long total, List<T> records) implements Serializable {

    public static <T> PageResult<T> of(long total, List<T> records) {
        return new PageResult<>(total, records);
    }

    public static <T> PageResult<T> empty() {
        return new PageResult<>(0, Collections.emptyList());
    }
}
