package com.hiox.tools.docs;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

import java.util.ArrayList;
import java.util.List;

/**
 * document_delivery（R2）：推送说明书/固件/驱动下载附件。
 * 只允许引用库内 docId —— 杜绝模型外链幻觉的最后一道闸。
 */
@Deprecated
@Capability(com.hiox.agent.tool.Tool.class)
public final class DocumentDeliveryTool implements AgentTool {

    private final SupportDocRepository repo;

    public DocumentDeliveryTool(SupportDocRepository repo) {
        this.repo = repo;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.parallel(3000, 8, 2000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.property(schema, "docId", "string", "文档编号，如 D55");
        JsonSchemaBuilder.property(schema, "keyword", "string", "标题关键词，如 安装、固件");
        return new ToolSpec("document_delivery",
                "查找并向用户推送官方技术资料下载（操作手册/固件/驱动/案例）。"
                        + "用户要资料、说明书时调用；返回后系统展示下载卡片。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        List<SupportDocRepository.SupportDoc> hits =
                args.hasNonNull("docId") && !args.get("docId").asText().isBlank()
                        ? repo.byId(args.get("docId").asText()).map(List::of).orElse(List.of())
                        : repo.search(args.path("keyword").asText(""), 3);

        if (hits.isEmpty()) {
            return ToolResult.text("[document_delivery] 未找到相关文档，请确认型号或联系人工索取。");
        }
        var attachments = new ArrayList<Attachment>();
        var obs = new StringBuilder("[document_delivery] 可推送 ").append(hits.size())
                .append(" 份资料：\n");
        for (var d : hits) {
            attachments.add(Attachment.document(d.docId(), d.title(), d.downloadUrl(),
                    d.format(), d.sizeLabel()));
            ctx.session().slots().put(com.hiox.agent.session.SlotMemory.LAST_DOC_ID, d.docId());
            obs.append("- 《").append(d.title()).append("》(")
                    .append(d.version()).append(", ").append(d.format()).append(")\n");
        }
        return ToolResult.withAttachments(obs.toString(), attachments);
    }
}
