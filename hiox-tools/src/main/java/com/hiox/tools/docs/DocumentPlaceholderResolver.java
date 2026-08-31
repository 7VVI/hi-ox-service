package com.hiox.tools.docs;

import com.hiox.agent.dto.Attachment;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.common.spi.Capability;

import java.util.Optional;

/** 【文档:D55】占位符解析器：只允许引用文档库内存在的编号。 */
@Capability(com.hiox.agent.finalize.PlaceholderResolver.class)
public final class DocumentPlaceholderResolver implements PlaceholderResolver {

    private final SupportDocRepository repo;

    public DocumentPlaceholderResolver(SupportDocRepository repo) {
        this.repo = repo;
    }

    @Override
    public String prefix() {
        return "文档";
    }

    @Override
    public Optional<Attachment> resolve(String id) {
        return repo.byId(id).map(d ->
                Attachment.document(d.docId(), d.title(), d.downloadUrl(), d.format(), d.sizeLabel()));
    }
}
