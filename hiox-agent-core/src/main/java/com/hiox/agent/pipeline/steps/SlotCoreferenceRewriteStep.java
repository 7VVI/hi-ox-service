package com.hiox.agent.pipeline.steps;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;
import com.hiox.agent.session.SlotMemory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 指代消解第一层：基于槽位的规则改写（零成本、确定性）。
 * 命中"它/这款/该型号/这个文档…"等指代表达且槽位唯一时，将实体名回填进工作文本。
 *
 * 第二层（小模型 LLM 改写）作为同 SPI 的另一 PreprocessStep 插件挂 order=32 即可叠加，
 * P1 提供；两层都失败仍有第三层：主模型看到完整近期原文，system prompt 要求自行消解。
 */
public class SlotCoreferenceRewriteStep implements PreprocessStep {

    /** 代词 + 可选的"的/性能/价格…"后缀；捕获组1为连接词。 */
    private static final Pattern ANAPHORA = Pattern.compile(
            "(它|这款|这个|该)(设备|产品|型号|机器|文档|说明书)?");

    @Override
    public String name() {
        return "slot-coreference-rewrite";
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public void apply(PreprocessContext ctx) {
        String text = ctx.workingText();
        SlotMemory slots = ctx.session.slots();

        // 只有当会话中存在实体记忆时才尝试消解
        Map<String, String> resolved = new LinkedHashMap<>();
        slots.get(SlotMemory.LAST_PRODUCT_NAME).ifPresent(v -> resolved.put("product", v));
        slots.get(SlotMemory.LAST_DOC_ID).ifPresent(v -> resolved.put("doc", v));
        if (resolved.isEmpty()) {
            return;
        }
        String entity = slots.productNameOrSku();
        if (entity == null) {
            return;
        }

        Matcher m = ANAPHORA.matcher(text);
        StringBuilder sb = new StringBuilder();
        boolean replaced = false;
        while (m.find()) {
            String suffix = m.group(2);
            String replacement = entity + (suffix == null ? "" : suffix);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
            replaced = true;
        }
        m.appendTail(sb);

        if (replaced) {
            ctx.setWorkingText(sb.toString());
            ctx.attrs().put("coreferenceResolvedBy", "slot-rule");
            ctx.session.slots().get(SlotMemory.LAST_PRODUCT_SKU)
                    .ifPresent(sku -> ctx.attrs().put("resolvedProductSku", sku));
        }
    }
}
