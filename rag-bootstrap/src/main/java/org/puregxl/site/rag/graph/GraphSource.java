package org.puregxl.site.rag.graph;

import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;
import org.puregxl.site.knowledge.util.KnowledgeChunkHashUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/** 本应用写入 LightRAG 的分块文件名。文档与分块 ID 可逆，内容版本与知识库归属等值校验。 */
record GraphSource(String collectionHash, String docId, String chunkId, String contentHash) {
    private static final Pattern FORMAT = Pattern.compile(
            "ragtest-v1\\.([a-f0-9]{64})\\.([A-Za-z0-9_-]+)\\.([A-Za-z0-9_-]+)\\.([a-f0-9]{64})\\.txt");

    static GraphSource from(IndexChunk chunk) {
        return new GraphSource(KnowledgeChunkHashUtils.sha256(chunk.collectionName()), chunk.docId(),
                chunk.id(), KnowledgeChunkHashUtils.sha256(chunk.content()));
    }

    String fileName() {
        return "ragtest-v1." + collectionHash + "." + encode(docId) + "." + encode(chunkId) + "." + contentHash + ".txt";
    }

    static GraphSource parse(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        var match = FORMAT.matcher(name);
        if (!match.matches()) {
            return null;
        }
        try {
            return new GraphSource(match.group(1), decode(match.group(2)), decode(match.group(3)), match.group(4));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String encode(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String id) {
        return new String(Base64.getUrlDecoder().decode(id), StandardCharsets.UTF_8);
    }
}
