package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.rag.faq.FaqEntry;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.storage.mysql.vo.FaqDeleteReqVO;
import com.hiox.storage.mysql.vo.FaqListVO;
import com.hiox.storage.mysql.vo.FaqRowVO;
import com.hiox.storage.mysql.vo.FaqSaveReqVO;
import com.hiox.server.service.console.ConsoleFaqService;
import com.hiox.storage.vector.FaqFilter;
import com.hiox.storage.vector.VectorFaqStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * FAQ 管理服务实现：向量存储（milvus/pgvector）类型化过滤检索 + manual 条目幂等写删。
 */
@Service
public class ConsoleFaqServiceImpl implements ConsoleFaqService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleFaqServiceImpl.class);

    private final VectorFaqStore faqStore;

    public ConsoleFaqServiceImpl(VectorFaqStore faqStore) {
        this.faqStore = faqStore;
    }

    @Override
    public FaqListVO list(String query, int limit) {
        if (!faqStore.available()) {
            return new FaqListVO(false, -1, List.of());
        }
        String q = query == null ? "" : query.trim();
        FaqFilter filter = q.isEmpty() ? FaqFilter.all() : FaqFilter.textLike(q);
        List<FaqRowVO> rows = faqStore.listEntries(filter, Math.min(Math.max(limit, 1), 500)).stream()
                .map(r -> new FaqRowVO(String.valueOf(r.id()), r.question(), r.answer(), r.source(),
                        r.category(), r.productLine(), r.problemType(), r.enabled()))
                .toList();
        return new FaqListVO(true, faqStore.count(), rows);
    }

    @Override
    public void setStatus(String id, boolean enabled) {
        Long numericId = parseId(id);
        if (numericId == null) {
            throw new ConsoleException("id 无效", 400);
        }
        // 向量库无 UPDATE 语义时由实现删旧重插：先取条目原样保留题目/答案/分类
        List<VectorFaqStore.FaqRow> rows = faqStore.listEntries(FaqFilter.byId(numericId), 5);
        if (rows.isEmpty()) {
            throw new ConsoleException("问答不存在：" + id, 404);
        }
        VectorFaqStore.FaqRow row = rows.get(0);
        try {
            if (faqStore.delete(FaqFilter.byId(numericId)) < 0) {
                throw new ConsoleException("启停失败：删除旧条目未生效", 500);
            }
            FaqEntry entry = new FaqEntry(row.question(), row.answer(),
                    row.productLine() == null || row.productLine().isBlank() ? "RTK" : row.productLine(),
                    nz(row.category()));
            entry.setSource(nz(row.source()).isEmpty() ? "manual" : row.source());
            com.hiox.rag.faq.FaqFieldExtractor.enrich(entry);
            faqStore.insertEntry(entry, enabled);
        } catch (ConsoleException e) {
            throw e;
        } catch (Exception e) {
            log.error("[faq-setStatus] 启停失败 id={} enabled={}", id, enabled, e);
            throw new ConsoleException("FAQ 启停失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public void save(FaqSaveReqVO req) {
        String question = nz(req.question());
        String answer = nz(req.answer());
        if (question.isEmpty() || answer.isEmpty()) {
            throw new ConsoleException("question/answer 必填");
        }
        if (!faqStore.available()) {
            throw new ConsoleException("向量存储或嵌入服务未配置，无法保存 FAQ", 503);
        }
        String productLine = req.productLine() == null || req.productLine().isBlank()
                ? "RTK" : req.productLine().trim();
        try {
            FaqEntry entry = new FaqEntry(question, answer, productLine, nz(req.category()));
            entry.setSource("manual");
            // 与 ingestFile 路径一致：补齐 models/keywords/problemType 等非空字段
            com.hiox.rag.faq.FaqFieldExtractor.enrich(entry);
            // 编辑：按旧自增 id 删旧条目；新增：按 source+question 兜底去重
            Long editId = parseId(req.id());
            if (editId != null) {
                if (faqStore.delete(FaqFilter.byId(editId)) < 0) {
                    throw new ConsoleException("编辑失败：删除旧条目未生效", 500);
                }
            } else {
                if (faqStore.delete(FaqFilter.sourceQuestion("manual", question)) < 0) {
                    throw new ConsoleException("保存失败：去重删除未生效", 500);
                }
            }
            faqStore.insertEntry(entry, true);
        } catch (ConsoleException e) {
            throw e;
        } catch (Exception e) {
            log.error("[faq-save] 保存失败 question={} answer={} productLine={} category={}",
                    question, answer, productLine, nz(req.category()), e);
            throw new ConsoleException("FAQ 保存失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public void delete(FaqDeleteReqVO req) {
        List<String> ids = req.ids() == null ? List.of()
                : req.ids().stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        if (ids.isEmpty()) {
            throw new ConsoleException("ids 必填");
        }
        if (ids.size() > 500) {
            throw new ConsoleException("单次最多删除 500 条", 400);
        }
        List<Long> numericIds = ids.stream().map(this::parseId).filter(java.util.Objects::nonNull).toList();
        if (numericIds.isEmpty()) {
            throw new ConsoleException("ids 无效", 400);
        }
        // 返回 -1 = 删除未生效（Milvus 实现已含复查重试），必须显式报错防止"假成功"
        if (faqStore.delete(FaqFilter.byIds(numericIds)) < 0) {
            throw new ConsoleException("FAQ 删除失败：向量存储未删除对应记录", 500);
        }
    }

    /** id 字符串 → long；非法返回 null（不做删除）。 */
    private Long parseId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            long v = Long.parseLong(id.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
