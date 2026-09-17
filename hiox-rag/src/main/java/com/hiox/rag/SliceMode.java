package com.hiox.rag;

/**
 * 切片策略（后台知识库文档设置）：不传 = AUTO 由摄取端按文档类型动态选择。
 *
 * <pre>
 * PARAGRAPH_TOKEN 按 Token+段落切：段落聚合到 token 预算（小段合并、超长段按句切、标题处优先断块、带重叠）
 * HEADING_TITLE  按标题段落切：txt,doc,pdf,url,docx,ppt,pptx,md
 * QA_PAIR        按问答对切片：txt,doc,pdf,url,docx,ppt,pptx,md
 * BY_LINE        按行切片：xls,xlsx,csv
 * CUSTOM         自定义切片（分隔符+长度区间+重叠）：txt,doc,pdf,url,docx,ppt,pptx,md
 * BY_PAGE        按页切片：pdf,ppt,pptx（依赖解析文本中的 [page:n] 标记）
 * SINGLE         按单个切片（整文档一块）：xls,xlsx,csv
 * AUTO           动态解析：表格类→按行，其余→按 Token+段落
 * </pre>
 */
public enum SliceMode {
    AUTO, PARAGRAPH_TOKEN, HEADING_TITLE, QA_PAIR, BY_LINE, CUSTOM, BY_PAGE, SINGLE;

    /** 解析后台传入（大小写不敏感、兼容数字编码）；未知值回落 AUTO。 */
    public static SliceMode of(String raw) {
        if (raw == null || raw.isBlank()) {
            return AUTO;
        }
        String s = raw.trim().toUpperCase();
        // 兼容数字编码（1/2/3/5/6/7，与参考产品一致，无 4）
        switch (s) {
            case "1": return HEADING_TITLE;
            case "2": return QA_PAIR;
            case "3": return BY_LINE;
            case "4": return PARAGRAPH_TOKEN;
            case "5": return CUSTOM;
            case "6": return BY_PAGE;
            case "7": return SINGLE;
            default:
                try {
                    return valueOf(s);
                } catch (IllegalArgumentException e) {
                    return AUTO;
                }
        }
    }

    /** 该策略支持按分隔符+长度+重叠自定义。 */
    public boolean customizable() {
        return this == CUSTOM;
    }
}
