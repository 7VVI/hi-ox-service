package com.hiox.storage.mysql.vo;

import java.util.List;

/** 事件回放 VO。 */
public record EventReplayVO(List<EventRowVO> events) {
}
