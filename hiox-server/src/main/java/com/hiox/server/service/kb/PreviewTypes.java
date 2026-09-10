package com.hiox.server.service.kb;

import com.hiox.rag.parse.TikaDocumentParser;

import java.util.Locale;
import java.util.Set;

/**
 * 预览类型分流（与上传/摄取支持的类型保持一致）：
 * <ul>
 *   <li>{@link #NATIVE}：浏览器可原生渲染——PDF 走内置阅读器（分页/缩放），
 *       文本类按 UTF-8 直接显示，图片直接显示；</li>
 *   <li>{@link #RENDERED}：Office/富文本类浏览器无法直接渲染——服务端用 Tika
 *       抽取文本渲染成只读 HTML 预览页（内容完整、转义安全）；</li>
 *   <li>其余（含无扩展名/未知二进制）：不支持预览，接口返回 415。</li>
 * </ul>
 */
public final class PreviewTypes {

    private PreviewTypes() {
    }

    /** 电子表格：xls/xlsx 走 POI 解析，csv/tsv 按分隔符解析，统一渲染成带行号/列标的网格。 */
    private static final Set<String> SPREADSHEET = Set.of("xls", "xlsx", "csv", "tsv");

    /** 浏览器原生渲染：PDF / 纯文本 / 常见图片。 */
    private static final Set<String> NATIVE = Set.of(
            "pdf", "txt", "md", "markdown", "json", "log", "xml",
            "yml", "yaml", "sql", "html", "htm",
            "png", "jpg", "jpeg", "gif", "webp", "bmp");

    /** 服务端渲染 HTML 预览：Office 系与富文本（与 TikaDocumentParser 支持集一致）。
     *  注：表格类（xls/xlsx/csv/tsv）走 { #SPREADSHEET} 网格渲染，不在本集合。 */
    private static final Set<String> RENDERED = Set.of(
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf");

    /** 扩展名（小写，无点）；无扩展名返回 ""。 */
    public static String extOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isNative(String ext) {
        return NATIVE.contains(ext);
    }

    public static boolean isRendered(String ext) {
        return RENDERED.contains(ext);
    }

    /** 是否电子表格（渲染成网格预览）。 */
    public static boolean isSpreadsheet(String ext) {
        return SPREADSHEET.contains(ext);
    }

    /** 是否 Markdown（服务端渲染成排版后的预览页）。 */
    public static boolean isMarkdown(String ext) {
        return "md".equals(ext) || "markdown".equals(ext);
    }

    /** 是否支持在线预览（原生或服务端渲染）。 */
    public static boolean previewable(String fileName) {
        String ext = extOf(fileName);
        return isNative(ext) || isRendered(ext) || isSpreadsheet(ext);
    }

    /** 是否为图片（图片类原生渲染需按 image/* 输出，文本类按 UTF-8 文本）。 */
    public static boolean isImage(String ext) {
        return Set.of("png", "jpg", "jpeg", "gif", "webp", "bmp").contains(ext);
    }

    /** 是否为纯文本（按 text/plain; charset=utf-8 输出，防止 HTML 在上行执行脚本）。 */
    public static boolean isPlainText(String ext) {
        return NATIVE.contains(ext) && !isImage(ext) && !"pdf".equals(ext);
    }

    /** 服务端渲染预览所需的解析器能力检查（复用摄取解析器，保证与入库内容一致）。 */
    public static boolean parserSupports(String fileName) {
        return new TikaDocumentParser().supports(fileName, null);
    }
}
