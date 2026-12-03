package org.puregxl.site.rag.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.puregxl.site.knowledge.service.KnowledgeIndexSource.IndexChunk;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LightRagClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> writes = new ArrayList<>();
    private final List<JsonNode> deletes = new ArrayList<>();
    private final IndexChunk current = new IndexChunk("11", "1", "kb_hr", "当前正文");
    private final IndexChunk previous = new IndexChunk("11", "1", "kb_hr", "之前正文");
    private final IndexChunk other = new IndexChunk("12", "10", "kb_hr", "别的文档");
    private HttpServer server;
    private LightRagClient client;
    private String currentPath;
    private Map<String, String> documents;

    @BeforeEach
    void start() throws Exception {
        currentPath = GraphSource.from(current).fileName();
        documents = Map.of(GraphSource.from(previous).fileName(), "old", GraphSource.from(other).fileName(), "other");
        var config = new GraphProperties();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String route = exchange.getRequestURI().getPath();
            var body = mapper.readTree(exchange.getRequestBody());
            Object response = switch (route) {
                case "/query" -> {
                    assertThat(body.path("only_need_context").asBoolean()).isTrue();
                    assertThat(body.path("include_references").asBoolean()).isTrue();
                    assertThat(exchange.getRequestHeaders().getFirst("X-API-Key")).isEqualTo("unit-key");
                    yield Map.of("response", "服务端文字", "references", List.of(
                            Map.of("file_path", "/uploads/" + currentPath), Map.of("file_path", "unrelated.txt")));
                }
                case "/documents/paginated" -> Map.of("documents", documents.entrySet().stream()
                        .map(e -> Map.of("file_path", e.getKey(), "id", e.getValue(), "status", "processed")).toList(),
                        "pagination", Map.of("has_next", false));
                case "/documents/texts" -> {
                    writes.add(body);
                    yield Map.of("status", "success");
                }
                case "/documents/delete_document" -> {
                    deletes.add(body);
                    yield Map.of("status", "deletion_started");
                }
                default -> throw new AssertionError(route);
            };
            byte[] data = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        config.getLightrag().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.getLightrag().setApiKey("unit-key");
        client = new LightRagClient(new OkHttpClient(), config);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void queryOnlyReturnsParseableRagTestSourceReferences() throws Exception {
        assertThat(client.query("问题", 3)).containsExactly(GraphSource.from(current));
    }

    @Test
    void replacingOneDocumentDeletesOnlyItsObsoleteVersionsAndIsIdempotent() throws Exception {
        client.replace("1", List.of(current), null);

        assertThat(writes).singleElement().satisfies(body -> {
            assertThat(body.get("file_sources").get(0).asText()).isEqualTo(currentPath);
            assertThat(body.get("texts").get(0).asText()).contains(current.content());
        });
        assertThat(deletes).singleElement().satisfies(body -> assertThat(body.path("doc_ids").toString()).isEqualTo("[\"old\"]"));
        documents = Map.of(currentPath, "current");
        client.replace("1", List.of(current), null);
        assertThat(writes).hasSize(1);
        assertThat(deletes).hasSize(1);

        client.replace("1", List.of(), "another-collection");
        assertThat(deletes).hasSize(1);
        client.replace("1", List.of(), null);
        assertThat(deletes).hasSize(2);
    }
}
