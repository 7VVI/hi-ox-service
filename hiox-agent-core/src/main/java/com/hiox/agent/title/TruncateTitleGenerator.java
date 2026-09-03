package com.hiox.agent.title;

import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * 现有兜底策略：首条消息折叠空白后截断。永不失败——编排器以此作为最后一级，
 * LLM 供应商熔断打开/失败时标题自动滑落到这里。
 */
@Capability(value = TitleGenerator.class, priority = 900)
public final class TruncateTitleGenerator implements TitleGenerator {

    private static final Logger log = LoggerFactory.getLogger(TruncateTitleGenerator.class);

    static final int TITLE_MAX_CHARS = 12;

    @Override
    public String name() {
        return "truncate-first-message";
    }

    /** 纯本地运算，无失败路径（接口的 throws 为签名约定，实现不抛）。 */
    @Override
    public String generateTitle(String firstTurnText, Duration timeout) {
        String t = firstTurnText == null ? "" : firstTurnText.replaceAll("\\s+", " ").trim();
        String title = t.length() <= TITLE_MAX_CHARS ? t : t.substring(0, TITLE_MAX_CHARS) + "…";
        log.debug("[title:truncate] '{}'", title);
        return title;
    }
}