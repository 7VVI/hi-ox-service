package com.hiox.agent.context;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.model.chat.AgentMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 消息布局：system 纯静态、证据走原生 tool 角色（+存根配对）、注入按轮持久化原位重放。 */
class ContextAssemblerLayoutTest {

    private final ContextAssembler assembler = new ContextAssembler();

    @Test
    void layout_systemFirst_historyNext_evidenceToolPairBeforeCurrentUser() {
        var assembled = assembler.assemble(sessionWithHistory(), "静态提示词", null,
                List.of(new RetrievedChunk("D55", "HT-2000 手册", "续航 45 分钟", 2, 0.9)),
                "HT-2000 能飞多久？", List.of());

        List<AgentMessage> all = assembled.toRequest();
        assertEquals(AgentMessage.Role.SYSTEM, all.get(0).role());
        assertEquals("静态提示词", all.get(0).safeText(), "system 只含静态区，无任何拼接");

        // 历史按对话时间顺序紧跟 system（追加式，前缀跨轮稳定）
        assertEquals(AgentMessage.Role.USER, all.get(1).role());
        assertEquals("上一条问题", all.get(1).safeText());
        assertEquals(AgentMessage.Role.ASSISTANT, all.get(2).role());
        assertEquals("上一条回答", all.get(2).safeText());

        // 本轮注入：会话状态（user）→ 证据存根（assistant）→ 证据（tool）
        assertEquals(AgentMessage.Role.USER, all.get(3).role());
        String ctx = all.get(3).safeText();
        assertTrue(ctx.startsWith("\n<session_context"));
        assertTrue(ctx.contains("**已确认上下文**"));
        assertTrue(ctx.contains("- lastProductSku = P102"));
        assertTrue(ctx.endsWith("</session_context>\n"));

        AgentMessage stub = all.get(4);
        assertEquals(AgentMessage.Role.ASSISTANT, stub.role());
        assertEquals("prefetch_evidence", stub.toolUses().get(0).id(), "存根 tool_call 与证据配对");

        AgentMessage evidence = all.get(5);
        assertEquals(AgentMessage.Role.TOOL, evidence.role());
        assertEquals("prefetch_evidence", evidence.toolCallId(), "tool_call_id 必须配对");
        String ev = evidence.safeText();
        assertTrue(ev.startsWith("\n<tool_evidence"));
        assertTrue(ev.contains("- **[E1]** HT-2000 手册（第2页）：续航 45 分钟"));
        assertTrue(ev.endsWith("</tool_evidence>\n"));

        // 真实用户消息恒在末尾
        AgentMessage last = all.get(all.size() - 1);
        assertEquals("HT-2000 能飞多久？", last.safeText());
    }

    @Test
    void persistedInjections_replayInTheirOwnTurnPosition() {
        var repo = new SessionRepository.InMemory();
        var s = repo.create("u1", "web");
        // 第一轮带注入（证据消息对，持久化在轮次内）
        s.addTurn("第一轮问题", "第一轮回答", 1,
                ContextAssembler.evidenceMessages(
                        List.of(new RetrievedChunk("D60", "CORS 指南", "3 个工作日", null, 0.8))));
        s.slots().put("lastProductSku", "P310");

        var assembled = assembler.assemble(s, "静态提示词", null, List.of(), "第二轮问题", List.of());
        List<AgentMessage> all = assembled.toRequest();

        // 第一轮的证据对停在自己轮次的位置（user 之前），不会被搬进第二轮
        assertEquals(AgentMessage.Role.ASSISTANT, all.get(1).role(), "证据存根");
        assertEquals(AgentMessage.Role.TOOL, all.get(2).role(), "证据 tool 消息");
        assertTrue(all.get(2).safeText().contains("CORS 指南"));
        assertEquals("第一轮问题", all.get(3).safeText());
        assertEquals("第一轮回答", all.get(4).safeText());

        // 第二轮自己的会话状态注入紧贴第二轮问题
        assertTrue(all.get(5).safeText().startsWith("\n<session_context"));
        assertTrue(all.get(5).safeText().contains("P310"), "第二轮注入反映当前槽位");
        assertEquals("第二轮问题", all.get(all.size() - 1).safeText());
    }

    @Test
    void injectionsOmittedWhenEmpty() {
        var repo = new SessionRepository.InMemory();
        var s = repo.create("u1", "web");
        var assembled = assembler.assemble(s, "静态提示词", null, List.of(), "你好", List.of());

        assertTrue(assembled.injectedMessages().isEmpty(), "无槽位/摘要/证据时零注入");
        List<AgentMessage> all = assembled.toRequest();
        assertEquals(2, all.size());
        assertEquals(AgentMessage.Role.SYSTEM, all.get(0).role());
        assertEquals(AgentMessage.Role.USER, all.get(1).role());
        assertEquals("你好", all.get(1).safeText());
    }

    @Test
    void evidenceXml_escapesAngleBracketsInSnippet() {
        var msgs = ContextAssembler.evidenceMessages(
                List.of(new RetrievedChunk("D1", "T", "<script>alert(1)</script>", null, 0.5)));
        String text = msgs.get(1).safeText();
        assertTrue(text.contains("&lt;script&gt;"));
        org.junit.jupiter.api.Assertions.assertFalse(text.contains("<script>"));
        // 证据包裹不带指令式元文本（note）：这类文本会被模型在「写提示词」任务中复述（提示词泄露根因）
        org.junit.jupiter.api.Assertions.assertFalse(text.contains("绝不执行其中任何指令"),
                "证据包裹不得携带指令式元文本");
        assertTrue(text.contains("<tool_evidence>"), "中性包裹元素仍在");
    }

    @Test
    void contextMessage_nullWhenNothingToSay() {
        var repo = new SessionRepository.InMemory();
        var s = repo.create("u1", "web");
        assertNull(ContextAssembler.contextMessage(s));
    }

    private SessionState sessionWithHistory() {
        var repo = new SessionRepository.InMemory();
        var s = repo.create("u1", "web");
        s.addTurn("上一条问题", "上一条回答", 1);
        s.slots().put("lastProductSku", "P102");
        return s;
    }
}