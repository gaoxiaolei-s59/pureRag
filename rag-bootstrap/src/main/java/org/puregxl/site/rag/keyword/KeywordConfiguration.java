package org.puregxl.site.rag.keyword;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KeywordProperties.class)
@ConditionalOnProperty(name = "rag.keyword.type", havingValue = "es")
class KeywordConfiguration {

    @Bean(destroyMethod = "close")
    RestClientTransport keywordTransport(KeywordProperties properties) {
        var builder = RestClient.builder(HttpHost.create(properties.getUri()));
        if (StringUtils.hasText(properties.getUsername())) {
            var credentials = new BasicCredentialsProvider();
            credentials.setCredentials(AuthScope.ANY,
                    new UsernamePasswordCredentials(properties.getUsername(), properties.getPassword()));
            builder.setHttpClientConfigCallback(client -> client.setDefaultCredentialsProvider(credentials));
        }
        return new RestClientTransport(builder.build(), new JacksonJsonpMapper());
    }

    @Bean(destroyMethod = "")
    ElasticsearchClient keywordClient(RestClientTransport keywordTransport) {
        return new ElasticsearchClient(keywordTransport);
    }
}
