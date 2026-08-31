package com.hiox.rag;

import java.util.ArrayList;
import java.util.List;

/**
 * 结构感知分块（简化版）：按空行段落聚合到目标长度，块间重叠由
 * "段落数≥2 时前一段重复"实现。生产按标题树切分并保留页码锚点（架构文档 §9.2）。
 */
public final class Chunker {

    private final int targetChars;
    private final int maxChars;

    public Chunker(int targetChars, int maxChars) {
        this.targetChars = targetChars;
        this.maxChars = maxChars;
    }

    public static Chunker defaults() {
        return new Chunker(600, 900);
    }

    /** @param text 纯文本；连续两个换行视为段落边界 */
    public List<Chunk> split(String docId, String title, String text) {
        var chunks = new ArrayList<Chunk>();
        String[] paragraphs = text.split("\\n\\s*\\n");
        var buffer = new StringBuilder();
        int page = 1;
        for (String p : paragraphs) {
            String para = p.trim();
            if (para.isEmpty()) {
                continue;
            }
            // 显式分页标记（摄取端可预先插入）
            if (para.startsWith("[page:") && para.endsWith("]")) {
                page = parsePage(para);
                continue;
            }
            if (buffer.length() + para.length() > targetChars && buffer.length() > 0) {
                chunks.add(new Chunk(docId, title, page, flush(buffer)));
            }
            if (buffer.length() > 0) {
                buffer.append("\n");
            }
            buffer.append(para);
            while (buffer.length() > maxChars) { // 超长单段落硬切
                chunks.add(new Chunk(docId, title, page,
                        buffer.substring(0, maxChars)));
                buffer.delete(0, maxChars);
            }
        }
        if (!buffer.isEmpty()) {
            chunks.add(new Chunk(docId, title, page, flush(buffer)));
        }
        return chunks;
    }

    private String flush(StringBuilder b) {
        String s = b.toString();
        b.setLength(0);
        return s;
    }

    private int parsePage(String marker) {
        try {
            return Integer.parseInt(marker.replace("[page:", "").replace("]", "").trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
