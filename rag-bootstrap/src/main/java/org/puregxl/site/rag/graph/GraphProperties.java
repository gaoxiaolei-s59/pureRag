package org.puregxl.site.rag.graph;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** type 为 lightrag 时启用外部图谱；关闭时不建立连接、不写入文档。 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.graph")
public class GraphProperties {
    private String type = "none";
    private boolean rebuildOnStartup;
    /** 回填单个 collection，可留空以回填全部知识库。 */
    private String rebuildCollection;
    private LightRag lightrag = new LightRag();

    @Data
    public static class LightRag {
        private String baseUrl = "http://127.0.0.1:9621";
        private String apiKey;
        private String queryMode = "hybrid";
        private int timeoutSeconds = 10;
    }
}
