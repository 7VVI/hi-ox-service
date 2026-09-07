package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.rag.faq.FaqEntry;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.storage.mysql.vo.FaqDeleteReqVO;
import com.hiox.storage.mysql.vo.FaqListVO;
import com.hiox.storage.mysql.vo.FaqRowVO;
import com.hiox.storage.mysql.vo.FaqSaveReqVO;
import com.hiox.server.service.console.ConsoleFaqService;
import com.hiox.storage.milvus.MilvusFaqStore;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * FAQ 管理服务实现：Milvus 标量过滤检索 + manual 条目幂等写删。
 */
@Service
public class ConsoleFaqServiceImpl implements ConsoleFaqService {

    private final MilvusFaqStore faqStore;

    public ConsoleFaqServiceImpl(MilvusFaqStore faqStore) {
        this.faqStore = faqStore;
    }

    @Override
    public FaqListVO list(String query, int limit) {
        if (!faqStore.available()) {
            return new FaqListVO(false, -1, List.of());
        }
        String q = query == null ? "" : query.trim();
        String expr = "";
        if (!q.isEmpty()) {
            String like = "%" + MilvusFaqStore.escapeExpr(q) + "%";
            expr = "question like \"" + like + "\" or answer like \"" + like + "\"";
        }
        List<FaqRowVO> rows = faqStore.listEntries(expr, Math.min(Math.max(limit, 1), 500)).stream()
                .map(r -> new FaqRowVO(r.question(), r.answer(), r.source(),
                        r.category(), r.productLine(), r.problemType()))
                .toList();
        return new FaqListVO(true, faqStore.count(), rows);
    }

    @Override
    public void save(FaqSaveReqVO req) {
        String question = nz(req.question());
        String answer = nz(req.answer());
        if (question.isEmpty() || answer.isEmpty()) {
            throw new ConsoleException("question/answer 必填");
        }
        if (!faqStore.available()) {
            throw new ConsoleException("Milvus 或嵌入服务未配置，无法保存 FAQ", 503);
        }
        String productLine = req.productLine() == null || req.productLine().isBlank()
                ? "RTK" : req.productLine().trim();
        try {
            FaqEntry entry = new FaqEntry(question, answer, productLine, nz(req.category()));
            entry.setSource("manual");
            faqStore.deleteByExpr("source == \"manual\" and question == \""
                    + MilvusFaqStore.escapeExpr(question) + "\"");
            faqStore.insertEntry(entry);
        } catch (ConsoleException e) {
            throw e;
        } catch (Exception e) {
            throw new ConsoleException("FAQ 保存失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public void delete(FaqDeleteReqVO req) {
        String source = nz(req.source());
        String question = nz(req.question());
        if (source.isEmpty() || question.isEmpty()) {
            throw new ConsoleException("source/question 必填");
        }
        faqStore.deleteByExpr("source == \"" + MilvusFaqStore.escapeExpr(source)
                + "\" and question == \"" + MilvusFaqStore.escapeExpr(question) + "\"");
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
