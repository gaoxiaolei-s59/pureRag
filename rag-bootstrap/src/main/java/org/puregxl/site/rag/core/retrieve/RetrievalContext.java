package org.puregxl.site.rag.core.retrieve;

import cn.hutool.core.util.StrUtil;
import lombok.Builder;
import lombok.Data;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.confirm.ConfirmCall;

import java.util.List;
import java.util.Map;

/**
 * 检索上下文（MCP + KB 结果的统一承载）
 */
@Data
@Builder
public class RetrievalContext {
    /**
     * MCP 召回的上下文
     */
    private String mcpContext;

    /**
     * KB 召回的上下文
     */
    private String kbContext;

    /**
     * 意图 ID -> 分片列表
     */
    private Map<String, List<RetrievedChunk>> intentChunks;

    /**
     * 参与最终上下文拼装的知识库 Chunk。
     * 顺序与最终喂给模型的顺序保持一致，供评测旁路直接读取。
     */
    private List<RetrievedChunk> retrievedChunks;

    /** 尚未执行的调用，保持子问题与意图节点的原始顺序。 */
    @Builder.Default
    private List<ConfirmCall> pendingCalls = List.of();

    /**
     * 是否存在 MCP 上下文
     */
    public boolean hasMcp() {
        return StrUtil.isNotBlank(mcpContext);
    }

    /**
     * 是否存在 KB 上下文
     */
    public boolean hasKb() {
        return StrUtil.isNotBlank(kbContext);
    }

    /**
     * 是否无任何上下文
     */
    public boolean isEmpty() {
        return !hasMcp() && !hasKb();
    }
}
