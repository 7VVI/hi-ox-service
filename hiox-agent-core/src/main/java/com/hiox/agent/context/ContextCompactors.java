package com.hiox.agent.context;

import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

public final class ContextCompactors {
    private ContextCompactors() {}

    public static List<ContextCompactor> defaults() {
        return List.of(new Micro(), new Snip(), new Fold(), new Summarize(), new RecentTurns());
    }

    public static final class Micro implements ContextCompactor {
        public String name() { return "micro"; }
        public double triggerRatio() { return 0.7; }

        public ContextFrame compact(ContextFrame frame, Support support) {
            List<List<AgentMessage>> history = frame.history().stream().map(turn -> turn.stream()
                    .filter(m -> !(m.role() == AgentMessage.Role.USER && m.safeText().startsWith("\n<session_context ")))
                    .map(Micro::compactJson).toList()).toList();
            return new ContextFrame(frame.prefix(), history, frame.summary(),
                    frame.prelude().stream().map(Micro::compactJson).toList(), frame.query(),
                    frame.exchanges().stream().map(Micro::compactJson).toList());
        }

        private static AgentMessage compactJson(AgentMessage message) {
            String text = message.safeText().strip();
            if (message.role() != AgentMessage.Role.TOOL || !(text.startsWith("{") || text.startsWith("["))) return message;
            try {
                String compact = Json.MAPPER.readTree(text).toString();
                return compact.length() < message.safeText().length() ? ContextText.withText(message, compact) : message;
            } catch (Exception ignored) {
                return message;
            }
        }
    }

    public static final class Snip implements ContextCompactor {
        public String name() { return "snip"; }
        public double triggerRatio() { return 0.7; }

        public ContextFrame compact(ContextFrame frame, Support support) {
            var pageReads = frame.messages().stream().flatMap(m -> m.toolUses().stream())
                    .filter(use -> "read_tool_result".equals(use.name()) || "recall_raw".equals(use.name())).map(AgentMessage.ToolUse::id)
                    .collect(java.util.stream.Collectors.toSet());
            UnaryOperator<AgentMessage> snip = m -> m.role() == AgentMessage.Role.TOOL
                    && !pageReads.contains(m.toolCallId())
                    ? ContextText.withText(m, ContextText.snip(m.safeText(), support.policy().snipChars())) : m;
            return new ContextFrame(frame.prefix(), frame.history().stream()
                    .map(turn -> turn.stream().map(snip).toList()).toList(), frame.summary(),
                    frame.prelude().stream().map(snip).toList(), frame.query(),
                    frame.exchanges().stream().map(snip).toList());
        }
    }

    public static final class Fold implements ContextCompactor {
        public String name() { return "fold"; }

        public ContextFrame compact(ContextFrame frame, Support support) {
            return new ContextFrame(frame.prefix(), frame.history().stream().map(t -> fold(t, 0, 600)).toList(),
                    frame.summary(), frame.prelude(), frame.query(), fold(frame.exchanges(), 1, 600));
        }
    }

    public static final class Summarize implements ContextCompactor {
        public String name() { return "full-summary"; }
        public double triggerRatio() { return 0.88; }

        public ContextFrame compact(ContextFrame frame, Support support) {
            int keepFrom = frame.history().size();
            int tokens = 0;
            while (keepFrom > 0 && frame.history().size() - keepFrom < support.policy().retainedTurns()) {
                int next = support.tokens(frame.history().get(keepFrom - 1));
                if (keepFrom < frame.history().size() && tokens + next > support.policy().keepRecentTokens()) break;
                tokens += next;
                keepFrom--;
            }
            int remove = keepFrom;
            if (remove <= 0) return frame;
            var old = frame.history().subList(0, remove).stream().flatMap(List::stream).toList();
            return new ContextFrame(frame.prefix(), frame.history().subList(remove, frame.history().size()),
                    support.summarize(frame.summary(), old), frame.prelude(), frame.query(), frame.exchanges());
        }
    }

    public static final class RecentTurns implements ContextCompactor {
        public String name() { return "recent-turns"; }
        public double triggerRatio() { return 0.95; }

        public ContextFrame compact(ContextFrame frame, Support support) {
            int from = Math.max(0, frame.history().size() - support.policy().retainedTurns());
            ContextFrame result = new ContextFrame(frame.prefix(), frame.history().subList(from, frame.history().size()),
                    frame.summary(), frame.prelude(), frame.query(), frame.exchanges());
            while (!support.fits(result) && !result.history().isEmpty()) {
                result = new ContextFrame(result.prefix(), result.history().subList(1, result.history().size()),
                        result.summary(), result.prelude(), result.query(), result.exchanges());
            }
            if (support.fits(result)) return result;
            result = new ContextFrame(result.prefix(), result.history(), result.summary(), List.of(), result.query(), result.exchanges());
            if (support.fits(result)) return result;
            var folded = fold(result.exchanges(), 0, 256);
            if (!folded.isEmpty()) {
                folded = List.of(ContextText.memory(extract(folded, support.policy().snipChars())));
            }
            return new ContextFrame(result.prefix(), result.history(), result.summary(), List.of(), result.query(), folded);
        }
    }

    static List<AgentMessage> fold(List<AgentMessage> messages, int keepLast, int chars) {
        var groups = new ArrayList<List<AgentMessage>>();
        for (int i = 0; i < messages.size(); i++) {
            var message = messages.get(i);
            var group = new ArrayList<AgentMessage>();
            group.add(message);
            if (!message.toolUses().isEmpty()) {
                while (i + 1 < messages.size() && messages.get(i + 1).role() == AgentMessage.Role.TOOL) {
                    group.add(messages.get(++i));
                }
            }
            groups.add(group);
        }
        long exchangeCount = groups.stream().filter(g -> !g.getFirst().toolUses().isEmpty()).count();
        var result = new ArrayList<AgentMessage>();
        for (var group : groups) {
            if (!group.getFirst().toolUses().isEmpty() && exchangeCount-- > keepLast) {
                result.add(ContextText.memory("工具执行记录（不是新的执行请求）：\n" + extract(group, chars)));
            } else {
                result.addAll(group);
            }
        }
        return List.copyOf(result);
    }

    private static String extract(List<AgentMessage> messages, int chars) {
        var text = new StringBuilder();
        for (var message : messages) {
            for (var tool : message.toolUses()) {
                text.append("已调用 ").append(tool.name()).append(" id=").append(tool.id()).append('\n');
            }
            if (!message.safeText().isBlank()) {
                text.append(message.role()).append(": ")
                        .append(ContextText.snip(message.safeText(), Math.max(80, chars / messages.size()))).append('\n');
            }
        }
        return ContextText.snip(text.toString(), chars);
    }
}
