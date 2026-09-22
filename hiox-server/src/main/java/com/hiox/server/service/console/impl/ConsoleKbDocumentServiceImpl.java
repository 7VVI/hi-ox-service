package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.SliceMode;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.storage.mysql.vo.KbDocSliceReqVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import com.hiox.storage.mysql.vo.KbSliceSavedVO;
import com.hiox.server.service.console.ConsoleKbDocumentService;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.oss.ObjectStorage;
import com.hiox.server.service.kb.PreviewTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档服务实现：归档清单 / 切片策略 / 原文件预览回源。
 */
@Service
public class ConsoleKbDocumentServiceImpl implements ConsoleKbDocumentService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleKbDocumentServiceImpl.class);

    /** 表格预览行列上限（超出截断并提示，防超大表格拖垮页面）。 */
    private static final int MAX_PREVIEW_ROWS = 500;
    private static final int MAX_PREVIEW_COLS = 60;

    /** 预览页共用外壳样式（顶部栏 + 内容区卡片），Markdown 与 Office 预览一致。 */
    private static final String PREVIEW_BASE_CSS = """
            :root { color-scheme: light; }
                  body { margin: 0; background: #f5f6f8; font: 14px/1.9 -apple-system, "Segoe UI", "Microsoft YaHei", sans-serif; color: #24292f; }
                  header { position: sticky; top: 0; background: #fff; border-bottom: 1px solid #e5e7eb; padding: 10px 20px; display: flex; gap: 12px; align-items: baseline; }
                  header b { font-size: 14px; }
                  header span { color: #8c8c8c; font-size: 12px; }
                  main { max-width: 900px; margin: 20px auto 60px; background: #fff; border: 1px solid #e5e7eb; border-radius: 10px; padding: 32px 40px; word-break: break-word; }
                  main > :first-child { margin-top: 0; }
                  .pagebreak { display: block; border-top: 1px dashed #d9d9d9; margin: 22px 0; color: #bfbfbf; font-size: 12px; text-align: center; }
            """;

    private final ConsoleQueryMapper consoleQuery;
    private final ChunkStore kbChunks;
    private final ObjectStorage storage;
    private final com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments;

    public ConsoleKbDocumentServiceImpl(ConsoleQueryMapper consoleQuery, ChunkStore kbChunks,
                                        ObjectStorage storage, com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments) {
        this.consoleQuery = consoleQuery;
        this.kbChunks = kbChunks;
        this.storage = storage;
        this.kbDocuments = kbDocuments;
    }

    @Override
    public List<KbDocVO> listArchived() {
        try {
            return consoleQuery.selectKbDocuments();
        } catch (Exception dbDown) {
            log.warn("[console] kb_document 查询不可用，降级 chunk 推导: {}", dbDown.toString());
            var counts = new LinkedHashMap<String, Integer>();
            kbChunks.all().forEach(c -> counts.merge(c.docId(), 1, Integer::sum));
            return counts.entrySet().stream()
                    .map(e -> new KbDocVO(e.getKey(), kbChunks.titleOf(e.getKey()).orElse(""),
                            null, null, null, null, e.getValue(), SliceMode.AUTO.name(),
                            "READY", 0, null, "", "", "", ""))
                    .sorted((a, b) -> Integer.compare(b.chunks(), a.chunks()))
                    .toList();
        }
    }

    @Override
    public KbSliceSavedVO saveSliceConfig(String docId, KbDocSliceReqVO req) {
        String libraryId = nz(req.libraryId());
        SliceMode effective = resolveSliceMode(req.sliceMode(), libraryId);
        int updated;
        try {
            updated = consoleQuery.attachDocument(docId, libraryId, effective.name(),
                    Json.toJson(req.sliceConfig() == null ? Map.of() : req.sliceConfig()));
        } catch (Exception e) {
            throw new ConsoleException("切片策略保存失败：" + e.getMessage(), 500);
        }
        if (updated == 0) {
            throw ConsoleException.notFound("文档");
        }
        return new KbSliceSavedVO(effective.name());
    }

    @Override
    public KbSliceSavedVO reslice(String docId) {
        var doc = kbDocuments.selectById(docId);
        if (doc == null) {
            throw ConsoleException.notFound("文档");
        }
        if (doc.getOssKey() == null || doc.getOssKey().isBlank()) {
            throw new ConsoleException("该文档没有归档原文件，无法重切（请重新上传）");
        }
        // 任务置回队列（保留当前 chunk_count 供失败回滚展示），Worker 3s 内按当前配置重跑
        kbDocuments.updateTaskState(docId, "PENDING", 0, "", doc.getChunkCount());
        SliceMode effective = SliceMode.of(doc.getSliceMode());
        log.info("[kb-ingest] 文档 {} 已手动重新入队重切（模式 {}）", docId, effective.name());
        return new KbSliceSavedVO(effective.name());
    }

    @Override
    public ResponseEntity<byte[]> loadFile(String docId) {
        KbDocVO meta;
        try {
            meta = consoleQuery.selectKbArchiveMeta(docId);
        } catch (Exception dbDown) {
            meta = null;
        }
        if (meta == null || meta.ossKey() == null || meta.ossKey().isBlank()) {
            throw ConsoleException.notFound("原文件归档");
        }
        byte[] data;
        try {
            data = storage.get(meta.ossKey());
        } catch (Exception e) {
            log.warn("[console] 预览回源失败 {}: {}", docId, e.toString());
            throw ConsoleException.notFound("原文件归档");
        }
        String mime = meta.mime() == null || meta.mime().isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE : meta.mime();
        String name = meta.ossKey().substring(meta.ossKey().lastIndexOf('/') + 1);
        String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, mime)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encodedName)
                .header("X-File-Name", encodedName)
                .body(data);
    }

    @Override
    public void rename(String docId, String title) {
        String base = title == null ? "" : title.trim();
        if (base.isEmpty()) {
            throw new ConsoleException("文档名称必填", 400);
        }
        KbDocVO meta = consoleQuery.selectKbArchiveMeta(docId);
        if (meta == null) {
            throw ConsoleException.notFound("文档");
        }
        String oldName = meta.fileName() == null ? "" : meta.fileName();
        // 后缀保护：输入若带旧后缀先剥掉，新完整文件名 = 新名称 + 原后缀
        String ext = oldName.lastIndexOf('.') > 0
                ? oldName.substring(oldName.lastIndexOf('.')) : "";
        if (!ext.isEmpty() && base.endsWith(ext)) {
            base = base.substring(0, base.length() - ext.length()).trim();
        }
        if (base.isEmpty()) {
            throw new ConsoleException("文档名称必填", 400);
        }
        try {
            kbDocuments.renameDocument(docId, base, base + ext);
        } catch (Exception e) {
            throw new ConsoleException("重命名失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public ResponseEntity<byte[]> download(String docId) {
        KbDocVO meta;
        try {
            meta = consoleQuery.selectKbArchiveMeta(docId);
        } catch (Exception dbDown) {
            meta = null;
        }
        if (meta == null || meta.ossKey() == null || meta.ossKey().isBlank()) {
            throw ConsoleException.notFound("原文件归档");
        }
        byte[] data;
        try {
            data = storage.get(meta.ossKey());
        } catch (Exception e) {
            log.warn("[console] 下载回源失败 {}: {}", docId, e.toString());
            throw ConsoleException.notFound("原文件归档");
        }
        String name = meta.ossKey().substring(meta.ossKey().lastIndexOf('/') + 1);
        String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName)
                .body(data);
    }

    /**
     * 在线预览（新窗口打开）。按类型分流：
     * <ul>
     *   <li>PDF → application/pdf inline（浏览器内置阅读器，可分页/缩放）；</li>
     *   <li>文本类（txt/md/csv/json/…）→ text/plain; charset=utf-8（按扩展名判定，
     *       不信任上传时的 mime；HTML 也按纯文本输出，杜绝脚本在上行执行）；</li>
     *   <li>图片 → image/*；SVG 以纯文本输出（可含脚本，不做原生渲染）；</li>
     *   <li>Office/富文本 → 服务端 Tika 抽取 + 只读 HTML 预览页；</li>
     *   <li>未知类型 → 415（前端已隐藏入口，此处兜底）。</li>
     * </ul>
     */
    @Override
    public ResponseEntity<byte[]> preview(String docId) {
        KbDocVO meta = consoleQuery.selectKbArchiveMeta(docId);
        if (meta == null) {
            throw ConsoleException.notFound("文档");
        }
        String name = meta.fileName() == null || meta.fileName().isBlank()
                ? (meta.title() == null ? docId : meta.title()) : meta.fileName();
        String ext = PreviewTypes.extOf(name);
        if (!PreviewTypes.previewable(name)) {
            throw new ConsoleException("该文件类型（" + (ext.isEmpty() ? "未知" : ext)
                    + "）暂不支持在线预览，请下载后查看", 415);
        }
        byte[] data;
        try {
            data = storage.get(meta.ossKey());
        } catch (Exception e) {
            log.warn("[console] 预览回源失败 {}: {}", docId, e.toString());
            throw ConsoleException.notFound("原文件归档");
        }
        String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        var base = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encodedName)
                .header("X-Content-Type-Options", "nosniff");
        if ("pdf".equals(ext)) {
            return base.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PDF_VALUE).body(data);
        }
        if (PreviewTypes.isImage(ext)) {
            String subtype = "jpg".equals(ext) ? "jpeg" : ext;
            return base.header(HttpHeaders.CONTENT_TYPE, "image/" + subtype).body(data);
        }
        if (PreviewTypes.isSpreadsheet(ext)) {
            // 电子表格：xls/xlsx 走 POI，csv/tsv 按分隔符解析 → 网格预览页（行号/列标/多 Sheet）
            return base.header(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                    .body(renderSpreadsheetPreview(name, data, ext));
        }
        if (PreviewTypes.isMarkdown(ext)) {
            // Markdown：服务端渲染预览页（顶部栏 + 内容区，前端渲染成排版后的文档）
            return base.header(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                    .body(renderMarkdownPreview(name, data));
        }
        if (PreviewTypes.isPlainText(ext)) {
            return base.header(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8").body(data);
        }
        // Office/富文本：抽取文本渲染只读预览页
        return base.header(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                .body(renderHtmlPreview(name, data));
    }

    /** 服务端渲染预览页：转义后的文档文本 + 轻量阅读版式（[page:n] 标记渲染为换页线）。 */
    private byte[] renderHtmlPreview(String name, byte[] data) {
        String text;
        try {
            text = new com.hiox.rag.parse.TikaDocumentParser().parse(data, name, null);
        } catch (Exception e) {
            log.warn("[console] 预览解析失败 {}: {}", name, e.toString());
            text = "（无法解析该文档内容，请下载后查看）";
        }
        String escaped = escapeHtml(text);
        String safeName = escapeHtml(name);
        String html = """
                <!doctype html>
                <html lang="zh-CN"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s · 预览</title>
                <style>
                  %s
                  main { white-space: pre-wrap; }
                </style></head>
                <body>
                <header><b>%s</b><span>服务端文本预览（原始版式请下载查看）</span></header>
                <main>%s</main>
                <script>
                  const main = document.querySelector('main');
                  main.innerHTML = main.innerHTML.replace(/\\[page:(\\d+)\\]/g, '<span class="pagebreak">— 第 $1 页 —</span>');
                </script>
                </body></html>
                """.formatted(safeName, PREVIEW_BASE_CSS, safeName, escaped);
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Markdown 预览页：与 Office 预览同一「顶部栏 + 内容区」外壳，
     * 正文为原始 Markdown（转义后内嵌），由页面内置的轻量渲染器排版成文档
     * （标题/列表/代码块/引用/表格/链接）——不依赖任何外部 CDN，内网可用。
     */
    private byte[] renderMarkdownPreview(String name, byte[] data) {
        String md = new String(data, StandardCharsets.UTF_8);
        String safeName = escapeHtml(name);
        String html = """
                <!doctype html>
                <html lang="zh-CN"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s · 预览</title>
                <style>
                  %s
                  main h1, main h2, main h3, main h4 { line-height: 1.4; margin: 1.4em 0 .6em; font-weight: 600; }
                  main h1 { font-size: 24px; padding-bottom: .3em; border-bottom: 1px solid #eaecef; }
                  main h2 { font-size: 19px; padding-bottom: .3em; border-bottom: 1px solid #eaecef; }
                  main h3 { font-size: 16px; }
                  main h4 { font-size: 14.5px; }
                  main p { margin: .7em 0; }
                  main ul, main ol { padding-left: 1.6em; margin: .7em 0; }
                  main li { margin: .25em 0; }
                  main code { background: #f2f4f7; border-radius: 4px; padding: .12em .35em; font-family: ui-monospace, Consolas, Menlo, monospace; font-size: .92em; }
                  main pre { background: #f6f8fa; border: 1px solid #eaecef; border-radius: 8px; padding: 12px 14px; overflow: auto; }
                  main pre code { background: none; padding: 0; font-size: 12.5px; line-height: 1.7; }
                  main blockquote { margin: .8em 0; padding: .1em 1em; color: #57606a; border-left: 4px solid #d0d7de; background: #fafbfc; }
                  main hr { border: none; border-top: 1px solid #e5e7eb; margin: 1.6em 0; }
                  main table { border-collapse: collapse; margin: 1em 0; display: block; overflow: auto; }
                  main th, main td { border: 1px solid #d0d7de; padding: 6px 12px; }
                  main th { background: #f6f8fa; font-weight: 600; }
                  main a { color: #1677ff; text-decoration: none; }
                  main a:hover { text-decoration: underline; }
                  main img { max-width: 100%%; }
                </style></head>
                <body>
                <header><b>%s</b><span>Markdown 渲染预览（原始文件请下载查看）</span></header>
                <main id="md"></main>
                <script id="md-src" type="text/plain">%s</script>
                <script>
                (function () {
                  var src = document.getElementById('md-src').textContent || '';
                  var esc = function (s) { return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); };
                  var inline = function (s) {
                    s = esc(s);
                    s = s.replace(/`([^`]+)`/g, '<code>$1</code>');
                    s = s.replace(/!\\[([^\\]]*)\\]\\(([^)\\s]+)[^)]*\\)/g, '<img alt="$1" src="$2">');
                    s = s.replace(/\\[([^\\]]+)\\]\\(([^)\\s]+)[^)]*\\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
                    s = s.replace(/\\*\\*([^*]+)\\*\\*/g, '<strong>$1</strong>');
                    s = s.replace(/(^|[^*])\\*([^*\\s][^*]*)\\*/g, '$1<em>$2</em>');
                    s = s.replace(/~~([^~]+)~~/g, '<del>$1</del>');
                    return s;
                  };
                  var lines = src.replace(/\\r\\n?/g, '\\n').split('\\n');
                  var out = [], i = 0, listType = null, para = [], inCode = false, codeBuf = [];
                  var flushPara = function () { if (para.length) { out.push('<p>' + inline(para.join(' ')) + '</p>'); para = []; } };
                  var closeList = function () { if (listType) { out.push('</' + listType + '>'); listType = null; } };
                  for (; i < lines.length; i++) {
                    var line = lines[i];
                    if (/^\\s*```/.test(line)) {
                      if (!inCode) { flushPara(); closeList(); inCode = true; codeBuf = []; continue; }
                      out.push('<pre><code>' + esc(codeBuf.join('\\n')) + '</code></pre>'); inCode = false; continue;
                    }
                    if (inCode) { codeBuf.push(line); continue; }
                    if (/^\\s*$/.test(line)) { flushPara(); closeList(); continue; }
                    var h = line.match(/^(#{1,4})\\s+(.*)$/);
                    if (h) { flushPara(); closeList(); out.push('<h' + h[1].length + '>' + inline(h[2]) + '</h' + h[1].length + '>'); continue; }
                    if (/^\\s*([-*_])\\s*\\1\\s*\\1[\\s\\1]*$/.test(line)) { flushPara(); closeList(); out.push('<hr>'); continue; }
                    if (/^\\s*>\\s?/.test(line)) { flushPara(); closeList(); out.push('<blockquote>' + inline(line.replace(/^\\s*>\\s?/, '')) + '</blockquote>'); continue; }
                    if (/^\\s*\\|.*\\|\\s*$/.test(line) && i + 1 < lines.length && /^\\s*\\|[\\s:|-]+\\|\\s*$/.test(lines[i + 1])) {
                      flushPara(); closeList();
                      var head = line.trim().replace(/^\\||\\|$/g, '').split('|');
                      i += 2;
                      var rows = [];
                      while (i < lines.length && /^\\s*\\|.*\\|\\s*$/.test(lines[i])) {
                        rows.push(lines[i].trim().replace(/^\\||\\|$/g, '').split('|')); i++;
                      }
                      i--;
                      var t = '<table><thead><tr>' + head.map(function (c) { return '<th>' + inline(c.trim()) + '</th>'; }).join('') + '</tr></thead><tbody>';
                      rows.forEach(function (r) { t += '<tr>' + r.map(function (c) { return '<td>' + inline(c.trim()) + '</td>'; }).join('') + '</tr>'; });
                      out.push(t + '</tbody></table>'); continue;
                    }
                    var ul = line.match(/^\\s*[-*+]\\s+(.*)$/);
                    var ol = line.match(/^\\s*\\d+[.)]\\s+(.*)$/);
                    if (ul || ol) {
                      flushPara();
                      var want = ul ? 'ul' : 'ol';
                      if (listType !== want) { closeList(); out.push('<' + want + '>'); listType = want; }
                      out.push('<li>' + inline((ul || ol)[1]) + '</li>');
                      continue;
                    }
                    closeList();
                    para.push(line.trim());
                  }
                  if (inCode && codeBuf.length) { out.push('<pre><code>' + esc(codeBuf.join('\\n')) + '</code></pre>'); }
                  flushPara(); closeList();
                  document.getElementById('md').innerHTML = out.join('\\n');
                })();
                </script>
                </body></html>
                """.formatted(safeName, PREVIEW_BASE_CSS, safeName, mdForScriptTag(md));
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 电子表格预览页：仿电子表格网格（列标 A/B/C…、行号 1/2/3…、单元格网格线、
     * 多 Sheet 底部切换）。xls/xlsx 用 POI 读取（含公式缓存值与日期/数字格式化），
     * csv/tsv 按分隔符解析（支持引号包裹）。行列超限截断并提示，避免超大表格拖垮页面。
     */
    private byte[] renderSpreadsheetPreview(String name, byte[] data, String ext) {
        List<String> sheets = new ArrayList<>();   // 每个 sheet 的名称
        List<List<List<String>>> grids = new ArrayList<>(); // 每个 sheet 的行列文本
        boolean truncated = false;
        try {
            if ("csv".equals(ext) || "tsv".equals(ext)) {
                char delim = "tsv".equals(ext) ? '\t' : ',';
                sheets.add(name);
                grids.add(parseDelimited(new String(data, StandardCharsets.UTF_8), delim));
            } else {
                try (var wb = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(data))) {
                    var formatter = new org.apache.poi.ss.usermodel.DataFormatter();
                    var evaluator = wb.getCreationHelper().createFormulaEvaluator();
                    for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                        var sheet = wb.getSheetAt(s);
                        sheets.add(sheet.getSheetName() == null || sheet.getSheetName().isBlank()
                                ? "Sheet" + (s + 1) : sheet.getSheetName());
                        var grid = new ArrayList<List<String>>();
                        int lastRow = Math.min(sheet.getLastRowNum(), MAX_PREVIEW_ROWS - 1);
                        for (int r = 0; r <= lastRow; r++) {
                            var row = sheet.getRow(r);
                            int cols = row == null ? 0 : Math.min(row.getLastCellNum(), MAX_PREVIEW_COLS);
                            var cells = new ArrayList<String>(cols);
                            for (int c = 0; c < cols; c++) {
                                var cell = row.getCell(c);
                                cells.add(cellText(cell, formatter, evaluator));
                            }
                            grid.add(cells);
                        }
                        if (sheet.getLastRowNum() + 1 > MAX_PREVIEW_ROWS) {
                            truncated = true;
                        }
                        grids.add(grid);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[console] 表格预览解析失败 {}: {}", name, e.toString());
            return renderHtmlPreview(name, data); // 解析失败退化为文本预览
        }
        if (grids.isEmpty()) {
            return renderHtmlPreview(name, data);
        }
        int maxCols = grids.stream().flatMap(List::stream)
                .mapToInt(List::size).max().orElse(0);
        if (maxCols > MAX_PREVIEW_COLS) {
            truncated = true;
        }
        String safeName = escapeHtml(name);
        var sheetsHtml = new StringBuilder();
        for (int s = 0; s < grids.size(); s++) {
            sheetsHtml.append("<section class=\"sheet").append(s == 0 ? " active" : "")
                    .append("\" data-sheet=\"").append(s).append("\">")
                    .append(renderGrid(grids.get(s), maxCols)).append("</section>");
        }
        var tabs = new StringBuilder();
        for (int s = 0; s < sheets.size(); s++) {
            tabs.append("<button class=\"tab").append(s == 0 ? " active" : "")
                    .append("\" data-target=\"").append(s).append("\">")
                    .append(escapeHtml(sheets.get(s))).append("</button>");
        }
        String note = truncated
                ? "仅显示前 " + MAX_PREVIEW_ROWS + " 行 / 前 " + MAX_PREVIEW_COLS + " 列（完整内容请下载查看）"
                : "原始文件请下载查看";
        String html = """
                <!doctype html>
                <html lang="zh-CN"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s · 预览</title>
                <style>
                  %s
                  body { display: flex; flex-direction: column; height: 100vh; overflow: hidden; }
                  main.sheet-wrap { flex: 1; margin: 0; max-width: none; border: none; border-radius: 0; padding: 0; overflow: auto; background: #fff; }
                  section.sheet { display: none; }
                  section.sheet.active { display: block; }
                  table.grid { border-collapse: separate; border-spacing: 0; font: 13px/1.6 -apple-system, "Segoe UI", "Microsoft YaHei", sans-serif; }
                  table.grid th, table.grid td { border-right: 1px solid #e1e4e8; border-bottom: 1px solid #e1e4e8; padding: 3px 8px; white-space: pre; max-width: 320px; overflow: hidden; text-overflow: ellipsis; }
                  table.grid thead th { position: sticky; top: 0; z-index: 3; background: #f6f8fa; color: #57606a; font-weight: 500; text-align: center; min-width: 76px; }
                  table.grid th.rowno { position: sticky; left: 0; z-index: 2; background: #f6f8fa; color: #57606a; font-weight: 500; text-align: right; min-width: 46px; width: 46px; }
                  table.grid thead th.corner { left: 0; z-index: 4; background: #eef1f4; min-width: 46px; }
                  table.grid td { color: #24292f; background: #fff; }
                  table.grid td.num { text-align: right; font-variant-numeric: tabular-nums; }
                  table.grid tr:nth-child(even) td { background: #fcfcfd; }
                  .sheet-tabs { flex-shrink: 0; display: flex; gap: 2px; align-items: flex-end; background: #f6f8fa; border-top: 1px solid #e1e4e8; padding: 4px 8px 0; overflow-x: auto; }
                  .sheet-tabs .tab { border: 1px solid #e1e4e8; border-bottom: none; background: #eceff2; color: #57606a; font-size: 12px; padding: 5px 14px; border-radius: 6px 6px 0 0; cursor: pointer; white-space: nowrap; }
                  .sheet-tabs .tab.active { background: #fff; color: #24292f; font-weight: 600; }
                </style></head>
                <body>
                <header><b>%s</b><span>表格预览（%s）</span></header>
                <main class="sheet-wrap">%s</main>
                <div class="sheet-tabs">%s</div>
                <script>
                  document.querySelectorAll('.sheet-tabs .tab').forEach(function (btn) {
                    btn.addEventListener('click', function () {
                      var idx = btn.getAttribute('data-target');
                      document.querySelectorAll('.sheet-tabs .tab').forEach(function (b) { b.classList.toggle('active', b === btn); });
                      document.querySelectorAll('section.sheet').forEach(function (s) {
                        s.classList.toggle('active', s.getAttribute('data-sheet') === idx);
                      });
                    });
                  });
                </script>
                </body></html>
                """.formatted(safeName, PREVIEW_BASE_CSS, safeName, note,
                sheetsHtml.toString(), tabs.toString());
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /** 网格 HTML：列标行（A/B/C…）+ 每行行号 + 单元格（数字右对齐）。 */
    private static String renderGrid(List<List<String>> grid, int maxCols) {
        var sb = new StringBuilder("<table class=\"grid\"><thead><tr><th class=\"corner\"></th>");
        for (int c = 0; c < maxCols; c++) {
            sb.append("<th>").append(columnLetter(c)).append("</th>");
        }
        sb.append("</tr></thead><tbody>");
        for (int r = 0; r < grid.size(); r++) {
            sb.append("<tr><th class=\"rowno\">").append(r + 1).append("</th>");
            List<String> cells = grid.get(r);
            for (int c = 0; c < maxCols; c++) {
                String v = c < cells.size() ? cells.get(c) : "";
                String cls = isNumeric(v) ? " class=\"num\"" : "";
                sb.append("<td").append(cls).append(">").append(escapeHtml(v)).append("</td>");
            }
            sb.append("</tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    /** 0 → A、25 → Z、26 → AA。 */
    private static String columnLetter(int index) {
        var sb = new StringBuilder();
        int i = index;
        while (i >= 0) {
            sb.insert(0, (char) ('A' + i % 26));
            i = i / 26 - 1;
        }
        return sb.toString();
    }

    /** 单元格文本：公式取缓存/求值结果，日期与数字按显示格式（DataFormatter）。 */
    private static String cellText(org.apache.poi.ss.usermodel.Cell cell,
                                   org.apache.poi.ss.usermodel.DataFormatter formatter,
                                   org.apache.poi.ss.usermodel.FormulaEvaluator evaluator) {
        if (cell == null) {
            return "";
        }
        try {
            return formatter.formatCellValue(cell, evaluator);
        } catch (Exception e) {
            try {
                return formatter.formatCellValue(cell);
            } catch (Exception ignore) {
                return "";
            }
        }
    }

    /** CSV/TSV 解析（RFC4180 风格：引号包裹、双引号转义、字段内可含分隔符与换行）。 */
    private static List<List<String>> parseDelimited(String text, char delim) {
        var rows = new ArrayList<List<String>>();
        var row = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(ch);
                }
                continue;
            }
            if (ch == '"' && field.length() == 0) {
                quoted = true;
            } else if (ch == delim) {
                row.add(field.toString());
                field.setLength(0);
            } else if (ch == '\n') {
                row.add(field.toString());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
                if (rows.size() >= MAX_PREVIEW_ROWS) {
                    return rows;
                }
            } else if (ch != '\r') {
                field.append(ch);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }

    private static boolean isNumeric(String v) {
        if (v == null || v.isBlank()) {
            return false;
        }
        String s = v.trim().replace(",", "");
        if (s.startsWith("-") || s.startsWith("+")) {
            s = s.substring(1);
        }
        if (s.isEmpty() || s.length() > 20) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isDigit(c) && c != '.') {
                return false;
            }
        }
        return s.chars().anyMatch(Character::isDigit);
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * 嵌入 &lt;script type="text/plain"&gt; 的 Markdown 源码：script 内是原始文本上下文，
     * 不能做 HTML 转义（否则 &gt; 会变成 &amp;gt; 破坏语法）；仅需防住提前闭合标签。
     * 渲染器自身会对输出做转义，XSS 安全由渲染层保证。
     */
    private static String mdForScriptTag(String md) {
        return md.replace("</script", "<\\/script").replace("<!--", "<\\!--");
    }

    /** 文档显式策略 > 库默认 > AUTO。 */
    private SliceMode resolveSliceMode(String requested, String libraryId) {
        SliceMode mode = SliceMode.of(requested);
        if (mode == SliceMode.AUTO && libraryId != null && !libraryId.isBlank()) {
            KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
            if (lib != null && lib.sliceMode() != null) {
                mode = SliceMode.of(lib.sliceMode());
            }
        }
        return mode;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
