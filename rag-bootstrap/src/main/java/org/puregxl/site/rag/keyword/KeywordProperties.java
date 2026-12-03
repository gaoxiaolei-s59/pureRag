package org.puregxl.site.rag.keyword;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties("rag.keyword")
public class KeywordProperties {
    private String uri = "http://127.0.0.1:9200";
    private String username;
    private String password;
    private String index = "ragtest-keyword-v1";
    private String analyzer = "standard";
    private String searchAnalyzer = "standard";
    private boolean rebuildOnStartup;
}
