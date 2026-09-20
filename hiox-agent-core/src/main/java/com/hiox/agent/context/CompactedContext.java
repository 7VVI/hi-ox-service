package com.hiox.agent.context;

import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 可验证的工作记忆。抽取式降级仅按规则保留事实，不保证语义无损。
 *
 * @param goal 当前目标、用户需求及约束
 * @param decisions 已决策事项、理由及已确认结论
 * @param openIssues 未解决问题、阻塞、错误和修复尝试
 * @param keyReferences 路径、变量、配置及资源引用
 */
public record CompactedContext(String goal, String decisions, String openIssues, String keyReferences) {
    private static final String MARKER = "[抽取式降级，可能有遗漏]";
    private static final List<String> TAGS = List.of("goal", "decisions", "open_issues", "key_references");
    private static final String EMPTY_XML = "<compacted_context><goal></goal><decisions></decisions>"
            + "<open_issues></open_issues><key_references></key_references></compacted_context>";
    private static final Pattern FENCE = Pattern.compile("\\A```(?:xml)?[ \\t]*\\R([\\s\\S]*?)\\R```\\z", Pattern.CASE_INSENSITIVE);
    private static final Pattern ISSUE = Pattern.compile(
            "(?i)bug|error|exception|fail|timeout|todo|blocked|错误|异常|失败|未解决|待办|待确认|阻塞|尝试|重试|修复|超时");
    private static final Pattern DECISION = Pattern.compile(
            "(?i)decid|because|chosen|confirmed|resolved|决定|决策|选择|采用|因为|原因|确认|改为|结论|成功|完成");
    private static final Pattern REFERENCE = Pattern.compile(
            "(?:https?://|[A-Za-z]:[\\\\/]|(?<![\\p{L}\\p{N}_])\\.{0,2}/|[A-Za-z0-9_.-]+/)[\\p{L}\\p{N}_./\\\\:@%+?=&~#-]+"
                    + "|\\b[A-Za-z_][\\w.-]*\\.(?:java|xml|yml|yaml|json|properties|sql|ts|tsx|vue|py|md)\\b"
                    + "|(?i:reference|路径|变量|配置|资源)\\s*[:=：]\\s*[`\"']?[^\\s`\"'<>，。；]+"
                    + "|`[A-Za-z_$][\\w.$-]*`|\\b[0-9a-fA-F]{64}\\b");
    private static final Set<String> ACKNOWLEDGEMENTS = Set.of("好", "好的", "谢谢", "收到", "明白", "ok", "okay", "thanks");

    public CompactedContext {
        goal = checked(goal);
        decisions = checked(decisions);
        openIssues = checked(openIssues);
        keyReferences = checked(keyReferences);
        if (goal.isBlank() && decisions.isBlank() && openIssues.isBlank() && keyReferences.isBlank()) {
            throw new IllegalArgumentException("摘要不能为空");
        }
    }

    /** 固定根节点、字段顺序和转义；绝不截断序列化后的 XML。 */
    public String toXml() {
        return "<compacted_context><goal>" + escape(goal) + "</goal><decisions>" + escape(decisions)
                + "</decisions><open_issues>" + escape(openIssues) + "</open_issues><key_references>"
                + escape(keyReferences) + "</key_references></compacted_context>";
    }

    /** 只接受四个唯一的纯文本字段。允许外围 XML 围栏及 XML 内置文本转义，不允许实体声明。 */
    public static CompactedContext parse(String xml) {
        if (xml == null) throw new IllegalArgumentException("摘要不能为空");
        String source = xml.strip();
        var fence = FENCE.matcher(source);
        if (fence.matches()) source = fence.group(1).strip();
        if (!source.startsWith("<compacted_context") || !source.endsWith("</compacted_context>")) {
            throw new IllegalArgumentException("摘要必须仅包含 compacted_context 根节点");
        }
        try {
            var factory = DocumentBuilderFactory.newInstance();
            // DOCTYPE 先按字面拒绝：不依赖具体 JAXP 实现是否支持某个加固属性。
            if (source.regionMatches(true, 0, "<?xml", 0, 5) ? source.substring(0, source.indexOf('>') + 1).toUpperCase(Locale.ROOT).contains("DOCTYPE")
                    : source.toUpperCase(Locale.ROOT).contains("<!DOCTYPE")) {
                throw new IllegalArgumentException("摘要禁止 DOCTYPE/实体声明");
            }
            harden(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true, true);
            harden(factory, "http://apache.org/xml/features/disallow-doctype-decl", true, true);
            harden(factory, "http://xml.org/sax/features/external-general-entities", false, false);
            harden(factory, "http://xml.org/sax/features/external-parameter-entities", false, false);
            harden(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false, false);
            harden(factory, XMLConstants.ACCESS_EXTERNAL_DTD, "", false);
            harden(factory, XMLConstants.ACCESS_EXTERNAL_SCHEMA, "", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> { throw new SAXException("禁止外部实体"); });
            builder.setErrorHandler(new DefaultHandler() {
                @Override public void error(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
            });
            var document = builder.parse(new InputSource(new StringReader(source)));
            Element root = document.getDocumentElement();
            if (document.getChildNodes().getLength() != 1 || !root.getTagName().equals("compacted_context")
                    || root.hasAttributes()) throw new IllegalArgumentException("非法摘要根节点");
            String[] fields = new String[4];
            for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node.getNodeType() == Node.TEXT_NODE && node.getTextContent().isBlank()) continue;
                if (!(node instanceof Element field) || field.hasAttributes()) {
                    throw new IllegalArgumentException("摘要只允许四个文本字段");
                }
                int index = TAGS.indexOf(field.getTagName());
                if (index < 0 || fields[index] != null) throw new IllegalArgumentException("摘要字段额外或重复");
                for (Node text = field.getFirstChild(); text != null; text = text.getNextSibling()) {
                    if (text.getNodeType() != Node.TEXT_NODE && text.getNodeType() != Node.CDATA_SECTION_NODE) {
                        throw new IllegalArgumentException("摘要字段不能包含嵌套元素或实体");
                    }
                }
                fields[index] = field.getTextContent();
            }
            if (Arrays.stream(fields).anyMatch(java.util.Objects::isNull)) {
                throw new IllegalArgumentException("摘要缺少必需字段");
            }
            return new CompactedContext(fields[0], fields[1], fields[2], fields[3]);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("摘要 XML 格式无效", e);
        }
    }

    /**
     * 旧四段分别合并；旧事实优先占用预算，剩余预算才用于新事实。
     * 最小预算 256（含标签、转义和降级标记），字段内按码点裁剪，不裁剪 XML。
     */
    public static CompactedContext extractive(String previous, List<AgentMessage> messages, int maxChars) {
        if (maxChars < 256) throw new IllegalArgumentException("maxChars 必须 >= 256");
        List<LinkedHashSet<String>> old = buckets();
        List<LinkedHashSet<String>> fresh = buckets();
        if (previous != null && !previous.isBlank()) {
            try {
                var parsed = parse(previous);
                var fields = List.of(parsed.goal(), parsed.decisions(), parsed.openIssues(), parsed.keyReferences());
                for (int i = 0; i < 4; i++) {
                    for (String line : fields.get(i).replace(MARKER, "").split("\\R")) add(old.get(i), line);
                }
            } catch (IllegalArgumentException e) {
                add(old.get(1), "[legacy事实，未结构化] " + previous);
            }
        }
        var toolNames = new HashMap<String, String>();
        var returned = new LinkedHashSet<String>();
        for (var message : messages) {
            if (message.role() == AgentMessage.Role.TOOL) returned.add(message.toolCallId());
            for (var tool : message.toolUses()) toolNames.put(tool.id(), tool.name());
        }
        for (var message : messages) {
            if (message.role() == AgentMessage.Role.TOOL) {
                String conclusion = toolConclusion(message.safeText());
                String fact = "工具 " + toolNames.getOrDefault(message.toolCallId(), "未关联工具") + "：" + conclusion;
                add(fresh.get(ISSUE.matcher(conclusion).find() ? 2 : 1), fact);
                references(conclusion, fresh.get(3));
                continue;
            }
            for (var tool : message.toolUses()) {
                if (!returned.contains(tool.id())) add(fresh.get(1), "工具 " + tool.name() + "：已调用，结果未确认");
            }
            for (String line : message.safeText().split("[\\r\\n]+|(?<=[。！？])")) {
                line = line.strip();
                if (line.isEmpty() || ACKNOWLEDGEMENTS.contains(line.toLowerCase(Locale.ROOT))) continue;
                String fact = message.role() + ": " + line;
                if (message.role() == AgentMessage.Role.USER) add(fresh.get(0), fact);
                // 降级路径按高召回处理：助手结论进决策段，不能静默消失。
                if (message.role() == AgentMessage.Role.ASSISTANT) add(fresh.get(1), fact);
                if (ISSUE.matcher(line).find()) add(fresh.get(2), fact);
                if (DECISION.matcher(line).find()) add(fresh.get(1), fact);
                if (message.role() == AgentMessage.Role.SUMMARY) add(fresh.get(1), "[legacy事实] " + line);
                references(line, fresh.get(3));
            }
            for (String image : message.imageUrls()) add(fresh.get(3), image);
        }
        for (int i = 0; i < 4; i++) fresh.get(i).removeAll(old.get(i));
        String[] result = {MARKER, "", "", ""};
        int budget = maxChars - EMPTY_XML.length() - escape(MARKER).length();
        budget = appendBounded(result, old, budget);
        appendBounded(result, fresh, budget);
        return new CompactedContext(result[0], result[1], result[2], result[3]);
    }

    /** 加固属性逐个尽力设置：必需项不被支持时 fail-closed，避免降级成“可解析 DOCTYPE”。 */
    private static void harden(DocumentBuilderFactory factory, String name, boolean value, boolean required) {
        try {
            factory.setFeature(name, value);
        } catch (Exception unsupported) {
            if (required) throw new IllegalArgumentException("摘要解析器缺少必需的安全特性: " + name, unsupported);
        }
    }

    private static void harden(DocumentBuilderFactory factory, String name, Object value, boolean required) {
        try {
            factory.setAttribute(name, value);
        } catch (Exception unsupported) {
            if (required) throw new IllegalArgumentException("摘要解析器缺少必需的安全属性: " + name, unsupported);
        }
    }

    private static List<LinkedHashSet<String>> buckets() {
        return List.of(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    private static void add(Set<String> facts, String text) {
        String clean = clean(text).strip();
        if (!clean.isBlank()) facts.add(clean);
    }

    private static void references(String text, Set<String> target) {
        var matcher = REFERENCE.matcher(text);
        while (matcher.find()) add(target, matcher.group());
    }

    private static String toolConclusion(String text) {
        try {
            var node = Json.readTree(text);
            if (node == null || !node.isObject()) return "结果未确认；[工具正文省略]";
            boolean failed = node.path("success").isBoolean() && !node.path("success").asBoolean()
                    || node.path("ok").isBoolean() && !node.path("ok").asBoolean()
                    || node.hasNonNull("error") && !node.path("error").asText("").equals("false")
                    && !node.path("error").asText("object").isBlank()
                    || Set.of("error", "failed", "failure").contains(node.path("status").asText());
            boolean success = node.path("success").asBoolean(false) || node.path("ok").asBoolean(false)
                    || Set.of("success", "ok", "completed").contains(node.path("status").asText());
            var result = new StringBuilder(failed ? "失败" : success ? "成功" : "结果未确认");
            for (String field : List.of("summary", "conclusion", "message", "reason", "error", "reference", "path")) {
                var value = node.path(field);
                if (field.equals("error") && value.isObject()) value = value.path("message");
                if (value.isTextual() && !value.asText().isBlank()) {
                    // 引用必须完整；过长引用不制造一个被截断的假路径。
                    boolean reference = field.equals("reference") || field.equals("path");
                    String detail = clean(value.asText());
                    if (reference && escape(detail).length() > 256) continue;
                    result.append("；").append(field).append('=').append(reference ? detail : prefix(detail, 240));
                }
            }
            return result.toString();
        } catch (RuntimeException e) {
            // 非 JSON 工具只取短结论，绝不处理调用参数。
            String line = text.lines().filter(s -> !s.isBlank()).findFirst().orElse("");
            return (ISSUE.matcher(line).find() ? "失败/错误待确认；" : "结果未确认；") + prefix(clean(line), 160);
        }
    }

    private static int appendBounded(String[] result, List<LinkedHashSet<String>> facts, int budget) {
        String[] wanted = new String[4];
        int[] costs = new int[4];
        int[] quota = new int[4];
        for (int i = 0; i < 4; i++) {
            wanted[i] = String.join("\n", facts.get(i));
            if (!wanted[i].isEmpty() && !result[i].isEmpty()) wanted[i] = "\n" + wanted[i];
            costs[i] = escape(wanted[i]).length();
        }
        // 水位分配只在确实放不下时发生；不固定丢弃旧摘要的一半。
        for (int left = budget; left > 0;) {
            boolean allocated = false;
            for (int i = 0; i < 4 && left > 0; i++) {
                if (quota[i] < costs[i]) { quota[i]++; left--; allocated = true; }
            }
            if (!allocated) break;
        }
        for (int i = 0; i < 4; i++) {
            String piece;
            if (i == 3) {
                var wholeReferences = new ArrayList<String>();
                int used = 0;
                for (String reference : facts.get(i)) {
                    int cost = escape(reference).length() + (result[i].isEmpty() && wholeReferences.isEmpty() ? 0 : 1);
                    if (used + cost <= quota[i]) { wholeReferences.add(reference); used += cost; }
                }
                piece = String.join("\n", wholeReferences);
                if (!piece.isEmpty() && !result[i].isEmpty()) piece = "\n" + piece;
            } else {
                piece = prefix(wanted[i], quota[i]);
            }
            result[i] += piece;
            budget -= escape(piece).length();
        }
        return budget;
    }

    /** 字段文本预算按 XML 转义后的 UTF-16 长度计算，保留完整码点。 */
    private static String prefix(String text, int budget) {
        int end = 0;
        while (end < text.length()) {
            int next = end + Character.charCount(text.codePointAt(end));
            int cost = escape(text.substring(end, next)).length();
            if (cost > budget) break;
            budget -= cost;
            end = next;
        }
        return text.substring(0, end);
    }

    private static String checked(String text) {
        if (text == null) return "";
        if (!text.codePoints().allMatch(CompactedContext::xmlCharacter)) {
            throw new IllegalArgumentException("摘要含非法 XML 字符");
        }
        return text.strip();
    }

    private static String clean(String text) {
        var result = new StringBuilder();
        text.codePoints().forEach(cp -> result.appendCodePoint(xmlCharacter(cp) ? cp : 0xFFFD));
        return result.toString();
    }

    private static boolean xmlCharacter(int cp) {
        return cp == 9 || cp == 10 || cp == 13 || cp >= 0x20 && cp <= 0xD7FF
                || cp >= 0xE000 && cp <= 0xFFFD || cp >= 0x10000 && cp <= 0x10FFFF;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;").replace("\r", "&#13;");
    }
}
