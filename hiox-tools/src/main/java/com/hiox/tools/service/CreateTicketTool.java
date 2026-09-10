package com.hiox.tools.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.Ids;
import com.hiox.common.spi.Capability;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Deprecated
/** create_ticket（售后兜底）：工单入库，幂等键防重复建单。 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class CreateTicketTool implements AgentTool {

    private final Map<String, String> ticketsByClientKey = new ConcurrentHashMap<>();

    @Override
    public ToolSpec.Policy policy() {
        return new ToolSpec.Policy(5000, 5, 1500);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.property(schema, "issue", "string", "问题描述（含设备型号与故障现象）");
        JsonSchemaBuilder.property(schema, "orderNo", "string", "订单号（可选）");
        JsonSchemaBuilder.required(schema, "issue");
        return new ToolSpec("create_ticket",
                "创建售后服务工单。仅在排查无果或用户明确要求维修/退换时使用；"
                        + "成功后把工单号转告用户。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String issue = args.path("issue").asText("");
        String orderNo = args.path("orderNo").asText("");

        // 会话级幂等：同一会话只允许开一张进行中工单
        String clientKey = ctx.sessionId();
        String existed = ticketsByClientKey.get(clientKey);
        if (existed != null) {
            return ToolResult.text("[create_ticket] 该会话已存在工单 " + existed + "，无需重复提交。");
        }
        String ticketNo = Ids.id("TK");
        ticketsByClientKey.put(clientKey, ticketNo);
        // 生产: 落库+通知售后系统；P0: 内存占位演示
        return ToolResult.text("[create_ticket] 工单已创建: " + ticketNo
                + (orderNo.isBlank() ? "" : ", 关联订单 " + orderNo)
                + "; 摘要=" + issue);
    }

    Map<String, String> snapshotForOps() {
        return Map.copyOf(ticketsByClientKey);
    }
}
