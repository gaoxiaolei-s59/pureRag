/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.puregxl.site.rag.core.retrieve.channel;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.puregxl.site.rag.enums.SearchChannelType;
import org.puregxl.site.rag.core.intent.SubQuestionIntent;
import org.puregxl.site.infra.framework.convention.RetrievedChunk;
import org.puregxl.site.rag.config.SearchChannelProperties;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** 可选的 You.com 实时检索通道。 */
@Slf4j
@Component
public class WebSearchChannel implements SearchChannel {

    /**
     * API Key 环境变量名（团队约定，勿改）
     */
    private static final String ENV_API_KEY = "YDC_API_KEY";

    /**
     * 单次检索返回结果数量上限
     */
    private static final int MAX_COUNT = 20;

    /**
     * 结果数量默认值（配置非法时兜底）
     */
    private static final int DEFAULT_COUNT = 5;

    private final OkHttpClient httpClient;
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private final SearchChannelProperties properties;

    public WebSearchChannel(@Qualifier("syncHttpClient") OkHttpClient httpClient,
                                  SearchChannelProperties properties) {
        this.httpClient = httpClient;
        this.properties = properties;
    }

    @Override
    public Integer priority() {
        return 100;
    }

    private SearchChannelResult emptyResult() {
        return SearchChannelResult.builder().channelName(getName()).searchChannelType(getType())
                .retrievedChunks(List.of()).build();
    }

    @Override
    public String getName() {
        return "YouComWebSearch";
    }

    @Override
    public SearchChannelType getType() {
        return SearchChannelType.WEB_SEARCH;
    }

    @Override
    public boolean isEnabled(SubQuestionIntent context) {
        SearchChannelProperties.WebSearch config = properties.getChannels().getWebSearch();
        return config.isEnabled() && StrUtil.isNotBlank(resolveApiKey());
    }

    @Override
    public SearchChannelResult search(SubQuestionIntent context, int defaultTopK) {
        long startTime = System.currentTimeMillis();
        try {
            String query = context.getSubQuestion();
            if (StrUtil.isBlank(query)) {
                log.info("You.com 联网检索问题为空，跳过");
                return emptyResult();
            }

            SearchChannelProperties.WebSearch config = properties.getChannels().getWebSearch();
            HttpUrl httpUrl = HttpUrl.parse(config.getApiUrl());
            if (httpUrl == null) {
                log.warn("You.com 联网检索 api-url 配置非法：{}，返回空结果", config.getApiUrl());
                return emptyResult();
            }

            Request request = new Request.Builder()
                    .url(httpUrl.newBuilder()
                            .addQueryParameter("query", query)
                            .addQueryParameter("count", String.valueOf(resolveCount(config)))
                            .build())
                    .header("X-API-Key", resolveApiKey())
                    .get()
                    .build();

            // 按通道配置收紧超时；newBuilder 复用连接池与线程池，代价可忽略
            int timeoutSeconds = Math.max(1, config.getTimeoutSeconds());
            OkHttpClient client = httpClient.newBuilder()
                    .callTimeout(Duration.ofSeconds(timeoutSeconds))
                    .readTimeout(Duration.ofSeconds(timeoutSeconds))
                    .build();

            List<RetrievedChunk> chunks;
            try (Response response = client.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    // 401 鉴权失败 / 429 限流 / 5xx 服务端异常等统一降级为空结果（不打印 Key）
                    log.warn("You.com 联网检索请求失败, code={}, 返回空结果", response.code());
                    return emptyResult();
                }
                String body = response.body() != null ? response.body().string() : "";
                chunks = parseChunks(body, resolveCount(config));
            }

            long latency = System.currentTimeMillis() - startTime;
            log.info("You.com 联网检索完成，检索到 {} 个 Chunk，耗时 {}ms", chunks.size(), latency);

            return SearchChannelResult.builder()
                    .searchChannelType(SearchChannelType.WEB_SEARCH)
                    .channelName(getName())
                    .retrievedChunks(chunks)
                    .build();
        } catch (Exception e) {
            // 联网检索属于补充通道，任何异常（含超时、响应解析失败）都不允许向上抛出
            log.warn("You.com 联网检索失败，降级为空结果: {}", e.getMessage());
            return emptyResult();
        }
    }

    /**
     * 解析 You.com 响应为 RetrievedChunk 列表
     * <p>
     * 响应结构 {@code {"results": {"web": [...], "news": [...]}}}；
     * news 可能缺失，每条结果中除 url/title/description/snippets 之外的字段均视为可选，防御式读取
     * <p>
     * You.com 的 count 是「每 section」语义（web、news 各最多 count 条），这里合并两段后统一
     * 截断到 maxResults，使 count 对外表达「返回结果总条数上限」，与直觉一致
     */
    private List<RetrievedChunk> parseChunks(String body, int maxResults) throws Exception {
        JsonNode results = objectMapper.readTree(body).path("results");

        List<JsonNode> items = new ArrayList<>();
        collectItems(items, results.path("web"));
        collectItems(items, results.path("news"));

        // 初始分数为按名次递减的中性分数 1/(rank+1)：无量纲，仅表达通道内相对顺序，不与向量余弦 / BM25
        // 分数做量纲比较。多通道时 FusionPostProcessor(RRF) 会按各通道名次重算并覆盖此分；单通道且关闭
        // Rerank 时它保留本通道召回顺序；开启 Rerank 时最终由精排模型重新打分。去重处理器对 null 分数
        // 已空值安全，此分数非为其而设
        List<RetrievedChunk> chunks = new ArrayList<>();
        for (JsonNode item : items) {
            RetrievedChunk chunk = toChunk(item, chunks.size());
            if (chunk != null) {
                chunks.add(chunk);
            }
        }
        return chunks.size() > maxResults ? new ArrayList<>(chunks.subList(0, maxResults)) : chunks;
    }

    /** 保留来源链接供提示词引用。 */
    private RetrievedChunk toChunk(JsonNode item, int rank) {
        String url = item.path("url").asText("");
        String title = item.path("title").asText("");
        String description = item.path("description").asText("");

        StringBuilder text = new StringBuilder();
        if (StrUtil.isNotBlank(title)) {
            text.append("【").append(title).append("】\n");
        }
        if (StrUtil.isNotBlank(description)) {
            text.append(description).append('\n');
        }
        JsonNode snippets = item.path("snippets");
        if (snippets.isArray()) {
            for (JsonNode snippet : snippets) {
                String s = snippet.asText("");
                if (StrUtil.isNotBlank(s)) {
                    text.append(s).append('\n');
                }
            }
        }
        if (StrUtil.isNotBlank(url)) {
            text.append("来源: ").append(url);
        }

        String content = text.toString().trim();
        if (StrUtil.isBlank(content)) {
            return null;
        }
        return RetrievedChunk.builder()
                .id(StrUtil.isNotBlank(url) ? url : null)
                .text(content)
                .score(1.0f / (rank + 1))
                .build();
    }

    private void collectItems(List<JsonNode> items, JsonNode array) {
        if (array != null && array.isArray()) {
            array.forEach(items::add);
        }
    }

    /**
     * 解析结果数量：配置非法时回退默认值，超过上限截断
     */
    private int resolveCount(SearchChannelProperties.WebSearch config) {
        int count = config.getCount() > 0 ? config.getCount() : DEFAULT_COUNT;
        return Math.min(count, MAX_COUNT);
    }

    /**
     * 解析 API Key：优先取配置 api-key，为空回退环境变量 YDC_API_KEY
     */
    private String resolveApiKey() {
        String apiKey = properties.getChannels().getWebSearch().getApiKey();
        return StrUtil.isNotBlank(apiKey) ? apiKey : readEnv(ENV_API_KEY);
    }

    /**
     * 读取环境变量（可测试性：单元测试可覆盖此方法屏蔽真实环境）
     */
    protected String readEnv(String name) {
        return System.getenv(name);
    }

}
