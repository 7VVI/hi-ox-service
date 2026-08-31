package com.hiox.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 内存块存储（开发/测试可用）。 */
public final class InMemoryChunkStore implements ChunkStore {

    private final Map<String, List<Chunk>> byDoc = new ConcurrentHashMap<>();
    private final List<Chunk> flat = new CopyOnWriteArrayList<>();

    @Override
    public void replaceDocument(String docId, List<Chunk> chunks) {
        synchronized (this) {
            remove(docId);
            byDoc.put(docId, new ArrayList<>(chunks));
            flat.addAll(chunks);
        }
    }

    @Override
    public void remove(String docId) {
        synchronized (this) {
            var old = byDoc.remove(docId);
            if (old != null) {
                flat.removeAll(old);
            }
        }
    }

    @Override
    public List<Chunk> all() {
        return List.copyOf(flat);
    }

    @Override
    public int count() {
        return flat.size();
    }

    @Override
    public Optional<String> titleOf(String docId) {
        return Optional.ofNullable(byDoc.get(docId))
                .flatMap(l -> l.stream().findFirst())
                .map(Chunk::title);
    }
}
