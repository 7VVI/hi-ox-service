package com.hiox.server.service.wiki;

import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Wiki 生成 Worker（与图谱抽取 Worker 同骨架）：轮询 wiki_status=PENDING 且库开启 Wiki 的文档，
 * 生成摘要页 + 实体词条页（图谱可用时）+ 库级索引互链，失败自动重试（≤3 次）。
 */
@Component
public class WikiGenerateWorker {

    private static final Logger log = LoggerFactory.getLogger(WikiGenerateWorker.class);
    private static final int MAX_RETRIES = 3;

    private final KbDocumentMapper kbDocuments;
    private final WikiGenerateService generateService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public WikiGenerateWorker(KbDocumentMapper kbDocuments, WikiGenerateService generateService) {
        this.kbDocuments = kbDocuments;
        this.generateService = generateService;
    }

    @Scheduled(fixedDelay = 7000)
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            List<KbDocumentEntity> batch = kbDocuments.selectWikiProcessable();
            for (KbDocumentEntity doc : batch) {
                process(doc);
            }
        } catch (Exception e) {
            // 无崩溃原则：单轮失败只记日志，下一轮继续
            log.warn("[wiki] 轮询异常: {}", e.toString());
        } finally {
            running.set(false);
        }
    }

    private void process(KbDocumentEntity doc) {
        int attempted = doc.getWikiRetryCount() == null ? 0 : doc.getWikiRetryCount();
        kbDocuments.updateWikiState(doc.getDocId(), "PROCESSING", attempted, "");
        try {
            // 实体词条依赖图谱产物：图谱任务在途（排队或抽取中）时先让路——
            // 图谱是全部切片抽完才一次性写 Neo4j，提前跑只会拿到空实体生成半成品
            String graphStatus = doc.getGraphStatus() == null ? "" : doc.getGraphStatus();
            boolean graphInFlight = "PENDING".equals(graphStatus) || "PROCESSING".equals(graphStatus);
            if (graphInFlight && attempted < MAX_RETRIES - 1) {
                kbDocuments.updateWikiState(doc.getDocId(), "PENDING", attempted,
                        "等待图谱抽取完成");
                return;
            }
            // 图谱 READY 才生成实体词条；FAILED/未启用则退化为摘要页 + 索引页
            boolean includeEntityPages = "READY".equals(graphStatus);
            int pages = generateService.generateForDoc(doc, includeEntityPages);
            kbDocuments.updateWikiState(doc.getDocId(), "READY", 0, "");
            log.info("[wiki] {} 完成（{} 页）", doc.getDocId(), pages);
        } catch (Exception e) {
            int retry = attempted + 1;
            boolean giveUp = retry >= MAX_RETRIES;
            kbDocuments.updateWikiState(doc.getDocId(), giveUp ? "FAILED" : "PENDING",
                    retry, trim(e.toString()));
            log.warn("[wiki] {} 第 {} 次生成失败{}: {}", doc.getDocId(), retry,
                    giveUp ? "（已达上限，置 FAILED）" : "（将自动重试）", e.toString());
        }
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 500 ? s : s.substring(0, 500);
    }
}
