package com.hiox.agent.dto;

/** 澄清选项按钮。 */
public record ClarifyOption(String id, String label, String hint) {

    public static ClarifyOption of(String id, String label, String hint) {
        return new ClarifyOption(id, label, hint);
    }
}
