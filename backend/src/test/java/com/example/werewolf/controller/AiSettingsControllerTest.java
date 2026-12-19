package com.example.werewolf.controller;

import com.example.werewolf.ai.*;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.junit.jupiter.api.Assertions.*;

/** 本机模拟服务验证真实出站请求、参数兼容与安全结果，不读取用户密钥或调用收费模型。 */
class AiSettingsControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private MockMvc mvc;
    private String base;
    private final AtomicReference<String> reply = new AtomicReference<>("{\"data\":[]}");
    private final AtomicInteger remoteStatus = new AtomicInteger(200), calls = new AtomicInteger();
    private final AtomicReference<String> method = new AtomicReference<>(), path = new AtomicReference<>(), authorization = new AtomicReference<>(), requestBody = new AtomicReference<>();
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/custom/v1";
        server.createContext("/", exchange -> {
            calls.incrementAndGet(); method.set(exchange.getRequestMethod()); path.set(exchange.getRequestURI().getPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Location", base + "/redirect-target");
            exchange.sendResponseHeaders(remoteStatus.get(), bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); } catch (java.io.IOException ignored) { /* 响应过大时客户端主动取消。 */ }
        });
        server.start(); mvc = MockMvcBuilders.standaloneSetup(new AiSettingsController(mapper)).build();
    }
    @AfterEach void close() { server.stop(0); }
    private MockHttpServletResponse send(String endpoint, Object body) throws Exception {
        var response = mvc.perform(post("/api/ai/" + endpoint).contentType(MediaType.APPLICATION_JSON)
                .header("X-Werewolf-AI", "1").content(mapper.writeValueAsBytes(body))).andReturn().getResponse();
        assertEquals("no-store", response.getHeader("Cache-Control")); return response;
    }
    private ModelConnection connection() { return new ModelConnection(base + "/", "test-secret"); }
    private LlmConfig config(DecisionMode mode) {
        return new LlmConfig(base, "test-secret", "selected-model", .3, 64, mode, 10, TokenLimitParameter.MAX_COMPLETION_TOKENS, false, ToolChoiceMode.AUTO);
    }
    private String toolReply(String arguments) throws Exception {
        return mapper.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "message",
                Map.of("tool_calls", List.of(Map.of("type", "function", "function", Map.of("name", "connection_test", "arguments", arguments))))))));
    }
    @Test void listsAllUniqueSortedIdsWithoutRequiringAModelOrExposingMetadata() throws Exception {
        reply.set("{\"data\":[{\"id\":\"z-model\",\"private\":\"test-secret\"},{\"id\":\"a-model\"},{\"id\":\"z-model\"}]}");
        var response = send("models", connection());
        assertEquals(200, response.getStatus());
        assertEquals(List.of("a-model", "z-model"), mapper.convertValue(mapper.readTree(response.getContentAsString()).path("models"),
                new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { }));
        assertEquals("GET", method.get()); assertEquals("/custom/v1/models", path.get());
        assertEquals("Bearer test-secret", authorization.get()); assertEquals("", requestBody.get());
        assertFalse(response.getContentAsString().contains("private")); assertFalse(response.getContentAsString().contains("test-secret"));
    }
    @Test void supportsEmptyListsAndServicesWithoutAuthentication() throws Exception {
        var response = send("models", new ModelConnection(base, ""));
        assertEquals(200, response.getStatus()); assertEquals(0, mapper.readTree(response.getContentAsString()).path("models").size());
        assertNull(authorization.get());
    }
    @Test void malformedListsAndInvalidJsonReturnSafeErrors() throws Exception {
        for (String data : List.of("not json test-secret", "{\"data\":{}}", "{\"data\":[{\"id\":null,\"key\":\"test-secret\"}]}")) {
            reply.set(data); var response = send("models", connection());
            assertEquals(502, response.getStatus()); assertFalse(response.getContentAsString().contains("test-secret"));
        }
        assertEquals(3, calls.get());
    }
    @Test void authenticationErrorsNeverReturnProviderResponseOrRetry() throws Exception {
        remoteStatus.set(401); reply.set("provider echoed test-secret and account details");
        var response = send("models", connection());
        assertEquals(502, response.getStatus()); assertTrue(response.getContentAsString(StandardCharsets.UTF_8).contains("认证"));
        assertFalse(response.getContentAsString().contains("test-secret")); assertEquals(1, calls.get());
    }
    @Test void oversizedModelListIsStoppedAtTheExistingResponseLimit() throws Exception {
        reply.set("{\"data\":[],\"padding\":\"" + "x".repeat(3 * 1024 * 1024) + "\"}");
        var response = send("models", connection());
        assertEquals(502, response.getStatus()); assertTrue(response.getContentAsString(StandardCharsets.UTF_8).contains("2 MB"));
        assertEquals(1, calls.get());
    }
    @Test void redirectsDoNotForwardCredentialsToAnotherEndpoint() throws Exception {
        remoteStatus.set(302); reply.set("test-secret");
        var response = send("models", connection());
        assertEquals(502, response.getStatus()); assertEquals(1, calls.get()); assertEquals("/custom/v1/models", path.get());
    }
    @Test void textTestUsesSelectedParametersOnceAndNeverEchoesModelOutput() throws Exception {
        reply.set("{\"choices\":[{\"message\":{\"content\":\"OK test-secret\"},\"finish_reason\":\"stop\"}]}");
        var response = send("test", config(DecisionMode.JSON));
        assertEquals(200, response.getStatus()); assertTrue(mapper.readTree(response.getContentAsString()).path("success").booleanValue());
        assertEquals("POST", method.get()); assertEquals("/custom/v1/chat/completions", path.get());
        var body = mapper.readTree(requestBody.get());
        assertEquals("selected-model", body.path("model").asText()); assertEquals(.3, body.path("temperature").doubleValue());
        assertEquals(64, body.path("max_completion_tokens").intValue()); assertFalse(body.has("max_tokens"));
        assertFalse(body.path("enable_thinking").booleanValue()); assertFalse(body.has("tools"));
        assertEquals(1, calls.get()); assertFalse(response.getContentAsString().contains("test-secret"));
    }
    @Test void toolsAndStrictToolsVerifyOneCallWithoutChangingTheSelectedMode() throws Exception {
        for (var mode : List.of(DecisionMode.TOOLS, DecisionMode.TOOLS_STRICT)) {
            reply.set(toolReply("{\"status\":\"ok\"}")); var response = send("test", config(mode));
            assertEquals(200, response.getStatus());
            var body = mapper.readTree(requestBody.get());
            var function = body.path("tools").get(0).path("function");
            assertEquals("connection_test", function.path("name").asText());
            assertEquals(mode == DecisionMode.TOOLS_STRICT, function.path("strict").asBoolean());
            assertEquals("connection_test", body.path("tool_choice").path("function").path("name").asText());
            assertEquals(mode.name(), mapper.readTree(response.getContentAsString()).path("decisionMode").asText());
        }
        assertEquals(2, calls.get());
    }
    @Test void invalidToolArgumentsAreNotReportedAsSuccessfulConnectivityForThatMode() throws Exception {
        for (String arguments : List.of("{\"status\":\"wrong\"}", "{\"status\":\"ok\",\"status\":\"ok\"}", "{\"status\":\"ok\"}{}")) {
            reply.set(toolReply(arguments)); var response = send("test", config(DecisionMode.TOOLS));
            assertEquals(422, response.getStatus()); assertFalse(mapper.readTree(response.getContentAsString()).path("success").asBoolean());
            assertFalse(response.getContentAsString().contains(arguments));
        }
        assertEquals(3, calls.get());
    }
    @Test void emptyTruncatedOrMissingToolsRepliesHaveClearFailureResultsWithoutRetry() throws Exception {
        reply.set("{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"length\"}]}");
        assertEquals(422, send("test", config(DecisionMode.JSON)).getStatus());
        reply.set("{\"choices\":[{\"message\":{\"content\":\"plain text\"},\"finish_reason\":\"stop\"}]}");
        assertEquals(422, send("test", config(DecisionMode.TOOLS_STRICT)).getStatus()); assertEquals(2, calls.get());
    }
    @Test void customHeaderIsRequiredBeforeAnyOutboundRequest() throws Exception {
        for (String endpoint : List.of("models", "test")) {
            Object body = endpoint.equals("models") ? connection() : config(DecisionMode.JSON);
            var response = mvc.perform(post("/api/ai/" + endpoint).contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(body))).andReturn().getResponse();
            assertEquals(403, response.getStatus()); assertEquals("no-store", response.getHeader("Cache-Control"));
        }
        assertEquals(0, calls.get());
    }
    @Test void invalidConnectionsAreRejectedWithoutEchoingCredentials() throws Exception {
        for (String url : List.of("not a url test-secret", "https://user:test-secret@example.com/v1", "https://example.com/v1?key=test-secret", "http://example.com/v1")) {
            var response = send("models", Map.of("baseUrl", url, "apiKey", "test-secret"));
            assertEquals(400, response.getStatus()); assertFalse(response.getContentAsString().contains("test-secret"));
        }
        var invalid = mapper.valueToTree(config(DecisionMode.JSON));
        ((com.fasterxml.jackson.databind.node.ObjectNode)invalid).put("maxTokens", 0);
        assertEquals(400, send("test", invalid).getStatus()); assertEquals(0, calls.get());
    }
}
