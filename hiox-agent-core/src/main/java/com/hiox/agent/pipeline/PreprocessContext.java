package com.hiox.agent.pipeline;

import com.hiox.agent.dto.ClarifyOption;
import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.agent.session.SessionState;

import java.util.ArrayList;
import java.util.List;

/**
 * 前置处理管道的可变上下文。步骤按 order 顺序读写其中的字段，
 * 任一步骤失败不影响后续（continueOnFailure 步骤）。
 */
public final class PreprocessContext {

    public final SessionState session;
    /** 原始输入文本（TEXT / 语音转写文本 / 澄清回答）。 */
    public final String rawText;
    /** 规范化+指代消解后的工作文本，改写步骤按序覆盖。 */
    private String workingText;
    private RouterDecision route = RouterDecision.AGENT;
    private List<RetrievedChunk> evidence = new ArrayList<>();
    /** 路由/护栏判定需要澄清时填充。 */
    private boolean clarifyRequested;
    private String clarifyQuestion;
    private List<ClarifyOption> clarifyOptions = new ArrayList<>();
    /** 步骤间自由传参（如语音来源标记、审核命中词等）。 */
    private final java.util.Map<String, Object> attrs = new java.util.HashMap<>();

    public PreprocessContext(SessionState session, String rawText) {
        this.session = session;
        this.rawText = rawText == null ? "" : rawText;
        this.workingText = this.rawText;
    }

    public String workingText() {
        return workingText;
    }

    /** 原始输入文本（改写前）。 */
    public String rawText() {
        return rawText;
    }

    public void setWorkingText(String t) {
        if (t != null && !t.isBlank()) {
            this.workingText = t.trim();
        }
    }

    public RouterDecision route() {
        return route;
    }

    public void setRoute(RouterDecision r) {
        this.route = r == null ? RouterDecision.AGENT : r;
    }

    public List<RetrievedChunk> evidence() {
        return evidence;
    }

    public void setEvidence(List<RetrievedChunk> e) {
        this.evidence = e == null ? new ArrayList<>() : e;
    }

    public boolean isClarifyRequested() {
        return clarifyRequested;
    }

    public void requestClarify(String question, List<ClarifyOption> options) {
        this.clarifyRequested = true;
        this.clarifyQuestion = question;
        this.clarifyOptions = options;
    }

    public String clarifyQuestion() {
        return clarifyQuestion;
    }

    public List<ClarifyOption> clarifyOptions() {
        return clarifyOptions;
    }

    public java.util.Map<String, Object> attrs() {
        return attrs;
    }
}
