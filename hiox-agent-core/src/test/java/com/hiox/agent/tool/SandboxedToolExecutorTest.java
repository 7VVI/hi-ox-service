package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.agent.session.SessionState;
import com.hiox.common.Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxedToolExecutorTest {

    /** 睡眠工具：模拟挂死的外部依赖。 */
    static final class SleepyTool implements AgentTool {
        @Override
        public ToolSpec.Policy policy() {
            return new ToolSpec.Policy(150, 4, 4000);
        }

        @Override
        public ToolSpec spec() {
            ObjectNode schema = JsonSchemaBuilder.object();
            return new ToolSpec("sleepy", "睡眠", schema);
        }

        @Override
        public ToolResult execute(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode args)
                throws Exception {
            Thread.sleep(1500);
            return ToolResult.text("done");
        }
    }

    /** 必填参数工具。 */
    static final class StrictTool implements AgentTool {
        @Override
        public ToolSpec.Policy policy() {
            return ToolSpec.Policy.of(1000);
        }

        @Override
        public ToolSpec spec() {
            ObjectNode schema = JsonSchemaBuilder.object();
            JsonSchemaBuilder.property(schema, "docId", "string", "文档ID");
            JsonSchemaBuilder.required(schema, "docId");
            return new ToolSpec("strict", "需要docId", schema);
        }

        @Override
        public ToolResult execute(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode args) {
            return ToolResult.text("ok:" + args.path("docId").asText());
        }
    }

    private final SessionState session = new SessionState("s1", "u1", "web");

    @Test
    void hangingTool_timesOutQuickly_andYieldsFailureOutcome() {
        var registry = new ToolRegistry();
        registry.register(new SleepyTool());
        var exec = new SandboxedToolExecutor(registry);

        long t0 = System.currentTimeMillis();
        var outcome = exec.execute(ToolContext.of(session.id(), "t1", session),
                "sleepy", Json.MAPPER.createObjectNode());

        assertEquals(SandboxedToolExecutor.Status.TIMEOUT, outcome.status());
        assertTrue(System.currentTimeMillis() - t0 < 900, "超时必须在 policy 上限附近返回，而不是等工具自己结束");
        String obs = SandboxedToolExecutor.observationFor("sleepy", outcome);
        assertTrue(obs.contains("超时不可用"));
    }

    @Test
    void missingRequiredArgs_rejectedWithoutExecuting() {
        var registry = new ToolRegistry();
        registry.register(new StrictTool());
        var exec = new SandboxedToolExecutor(registry);

        var outcome = exec.execute(ToolContext.of(session.id(), "t2", session),
                "strict", Json.MAPPER.createObjectNode());

        assertEquals(SandboxedToolExecutor.Status.INVALID_ARGS, outcome.status());
        assertTrue(outcome.errorDetail().contains("docId"));
    }

    @Test
    void unknownTool_reportsNotFound_notThrown() {
        var exec = new SandboxedToolExecutor(new ToolRegistry());
        var outcome = exec.execute(ToolContext.of(session.id(), "t3", session),
                "nope", Json.MAPPER.createObjectNode());
        assertEquals(SandboxedToolExecutor.Status.NOT_FOUND, outcome.status());
    }

    @Test
    void throwingTool_translatedToFailedObservation_forModelSake() {
        var registry = new ToolRegistry();
        registry.register(new AgentTool() {
            @Override
            public ToolSpec.Policy policy() {
                return ToolSpec.Policy.of(500);
            }

            @Override
            public ToolSpec spec() {
                return new ToolSpec("boom", "抛错", JsonSchemaBuilder.object());
            }

            @Override
            public ToolResult execute(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode args) {
                throw new IllegalStateException("远程服务 503");
            }
        });
        var exec = new SandboxedToolExecutor(registry);
        var outcome = exec.execute(ToolContext.of(session.id(), "t4", session), "boom",
                Json.MAPPER.createObjectNode());
        assertEquals(SandboxedToolExecutor.Status.FAILED, outcome.status());
        assertTrue(outcome.errorDetail().contains("503"));
    }
}
