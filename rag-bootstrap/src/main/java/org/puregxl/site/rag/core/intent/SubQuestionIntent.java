package org.puregxl.site.rag.core.intent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.puregxl.site.rag.core.retrieve.channel.RetrievalScope;

import java.util.List;
import java.util.function.Supplier;

@Data
@NoArgsConstructor
public class SubQuestionIntent {
    private String subQuestion;
    private List<NodeScore> nodeScores;

    /** 并行通道共用当前子问题的有效库快照，不能序列化进业务消息或参与数据对象比较。 */
    @JsonIgnore
    @ToString.Exclude
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient RetrievalScope retrievalScope;

    public SubQuestionIntent(String subQuestion, List<NodeScore> nodeScores) {
        this.subQuestion = subQuestion;
        this.nodeScores = nodeScores;
    }

    public synchronized void setNodeScores(List<NodeScore> nodeScores) {
        this.nodeScores = nodeScores;
        this.retrievalScope = null;
    }

    /** 后处理可读取已由本地知识库通道解析的范围。仅开启联网通道时为空。 */
    @JsonIgnore
    public synchronized RetrievalScope resolvedScope() {
        return retrievalScope;
    }

    public synchronized RetrievalScope resolveScope(Supplier<RetrievalScope> resolver) {
        if (retrievalScope == null) {
            retrievalScope = resolver.get();
        }
        return retrievalScope;
    }
}
