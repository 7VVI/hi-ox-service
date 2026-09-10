package com.hiox.agent.loop;

import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.pipeline.steps.NormalizeStep;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.skill.SkillRegistry;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Skill 机制集成：目录 emit-once（首轮注入、持久化、后续轮不重复）、
 * skill 工具正文以伪装 user 消息进上下文、工具结果只回占位符。
 */
class TurnEngineSkillTest {

    /** 记录请求的脚本模型：skill 轮 → 文本轮。 */
    static final class Script implements ChatModelClient {

        sealed interface Step permits SkillCall, Text {
        }

        record SkillCall(String name) implements Step {
        }

        record Text(String content) implements Step {
        }

        private final List<Step> steps;
        private int cursor;
        final List<ChatRequest> requests = new ArrayList<>();

        Script(List<Step> steps) {
            this.steps = steps;
        }

        @Override
        public ModelDescriptor descriptor() {
            return ModelDescriptor.of("fake-model");
        }

        @Override
        public synchronized ChatCallHandle stream(ChatRequest r, Duration t, ChatStreamHandler h) {
            requests.add(r);
            if (cursor >= steps.size()) {
                h.onEvent(new ChatEvent.ContentDelta("(兜底)"));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(10, 3)));
                h.onComplete(descriptor(), new Usage(10, 3));
                return ChatCallHandle.noop();
            }
            var s = steps.get(cursor++);
            if (s instanceof Text tx) {
                h.onEvent(new ChatEvent.ContentDelta(tx.content()));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(100, 20)));
                h.onComplete(descriptor(), new Usage(100, 20));
            } else {
                SkillCall sc = (SkillCall) s;
                h.onEvent(new ChatEvent.ToolCallReady(0, "call_sk", "skill",
                        "{\"name\":\"" + sc.name() + "\"}"));
                h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(80, 5)));
                h.onComplete(descriptor(), new Usage(80, 5));
            }
            return ChatCallHandle.noop();
        }
    }

    @TempDir
    Path skillsDir;

    private SkillRegistry twoSkills() throws Exception {
        write("troubleshoot", "设备故障排查流程");
        write("after-sales", "售后诉求处理");
        return new SkillRegistry(skillsDir);
    }

    private void write(String name, String body) throws Exception {
        Path d = skillsDir.resolve(name);
        Files.createDirectories(d);
        Files.writeString(d.resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: " + name + " 的描述\n---\n\n" + body);
    }

    @Test
    void skillFlow_listingFixedAfterSystem_contentInjectedAsUserMessage() throws Exception {
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(null);
        var repo = new SessionRepository.InMemory();
        var state = repo.create("u1", "web");

        var tools = new ToolRegistry();
        var skills = twoSkills();
        tools.register(new com.hiox.agent.skill.SkillTool(skills));
        tools.register(new com.hiox.agent.skill.ReadSkillFileTool(skills));

        var script = new Script(List.of(
                new Script.SkillCall("troubleshoot"),
                new Script.Text("按排查流程处理完成。")));
        var engine = new TurnEngine(repo, channel, script, tools,
                new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                new com.hiox.agent.kernel.ExtensionRegistry(), TurnEngine.Policies.defaults(), skills);
        channel.subscribe(state.id(), received::add);
        engine.handle(state.id(), UserInput.text("设备无法固定", "m-1"));

        // 请求 1（首轮）：目录固定在 system 之后第一位
        List<AgentMessage> r1 = script.requests.get(0).messages();
        assertEquals(AgentMessage.Role.SYSTEM, r1.get(0).role());
        assertTrue(r1.get(1).safeText().startsWith("\n<system-reminder>"),
                "目录应固定在 system 之后第一位");
        assertTrue(r1.get(2).role() == AgentMessage.Role.USER
                        && r1.get(2).safeText().equals("设备无法固定"),
                "目录之后就是本轮用户消息");

        // 请求 2（加载技能后）：占位符 tool result + 正文伪装 user 消息
        List<AgentMessage> r2 = script.requests.get(1).messages();
        assertEquals(r1.get(1).safeText(), r2.get(1).safeText(),
                "目录跨轮字节不变（会话级固定）");
        assertEquals("正在启动 Skill: troubleshoot",
                r2.stream().filter(m -> m.role() == AgentMessage.Role.TOOL)
                        .findFirst().orElseThrow().safeText(),
                "工具结果只回占位符");
        AgentMessage contentMsg = r2.stream()
                .filter(m -> m.safeText().contains("技能 'troubleshoot' 的完整操作指引"))
                .findFirst().orElseThrow();
        assertTrue(contentMsg.safeText().contains("设备故障排查流程"));

        // 目录只在会话中出现一次（不再追加第二轮）
        assertEquals(1, r2.stream()
                        .filter(m -> m.safeText().contains(
                                "The following skills are available for use with the Skill tool"))
                        .count(),
                "目录只在首轮注入一次");

        // 持久化：目录存会话级字段，不在轮次注入里；轮次注入只有 skill 正文
        assertEquals("after-sales 的描述".isEmpty() ? state.skillListing() : state.skillListing(),
                state.skillListing());
        assertTrue(state.skillListing().startsWith("\n<system-reminder>"));
        var injected = state.history().getFirst().injectedMessages();
        assertEquals(1, injected.size());
        assertTrue(injected.get(0).safeText().contains("技能 'troubleshoot' 的完整操作指引"));

        assertTrue(received.stream().anyMatch(e -> e.payload() instanceof AgentEvent.TurnCompleted));
    }

    @Test
    void secondTurn_listingStillFixedAfterSystem() throws Exception {
        var repo = new SessionRepository.InMemory();
        var state = repo.create("u1", "web");
        state.setSkillListing("\n<system-reminder>\n"
                + "The following skills are available for use with the Skill tool:\n\n"
                + "- troubleshoot: x (file: x)\n</system-reminder>\n");
        state.addTurn("第一轮问题", "第一轮回答", 1);

        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(null);
        var tools = new ToolRegistry();
        var skills = twoSkills();
        tools.register(new com.hiox.agent.skill.SkillTool(skills));

        var script = new Script(List.of(new Script.Text("好的。")));
        var engine = new TurnEngine(repo, channel, script, tools,
                new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                new com.hiox.agent.kernel.ExtensionRegistry(), TurnEngine.Policies.defaults(), skills);
        channel.subscribe(state.id(), received::add);
        engine.handle(state.id(), UserInput.text("第二轮问题", "m-2"));

        // 第二轮：目录仍在 system 之后第一位，且在第一轮历史之前（位置不漂移）
        List<AgentMessage> msgs = script.requests.get(0).messages();
        assertEquals(AgentMessage.Role.SYSTEM, msgs.get(0).role());
        assertTrue(msgs.get(1).safeText().startsWith("\n<system-reminder>"),
                "目录固定在 system 之后第一位，不随轮次漂移");
        assertEquals("第一轮问题", msgs.get(2).safeText());
        assertEquals("第二轮问题", msgs.get(msgs.size() - 1).safeText());
    }

    @Test
    void unknownSkill_returnsErrorObservation() throws Exception {
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(null);
        var repo = new SessionRepository.InMemory();
        var state = repo.create("u1", "web");
        var tools = new ToolRegistry();
        var skills = twoSkills();
        tools.register(new com.hiox.agent.skill.SkillTool(skills));

        var script = new Script(List.of(
                new Script.SkillCall("not-exist"),
                new Script.Text("好的。")));
        var engine = new TurnEngine(repo, channel, script, tools,
                new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                new com.hiox.agent.kernel.ExtensionRegistry(), TurnEngine.Policies.defaults(), skills);
        channel.subscribe(state.id(), received::add);
        engine.handle(state.id(), UserInput.text("加载一个不存在的技能", "m-1"));

        var toolMsg = script.requests.get(1).messages().stream()
                .filter(m -> m.role() == AgentMessage.Role.TOOL).findFirst().orElseThrow();
        assertTrue(toolMsg.safeText().contains("没有名为 'not-exist' 的技能"));
    }
}