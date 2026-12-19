package com.example.werewolf.controller;

import com.example.werewolf.ai.*;
import com.example.werewolf.agent.DecisionDiagnostic.Code;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

/** 配置辅助接口：只探测用户当前提供的连接，不创建对局、不保存密钥或测试回复。 */
@RestController
@RequestMapping("/api/ai")
public class AiSettingsController {
    private final ObjectMapper mapper;
    private final OpenAiCompatibleClient client;
    public AiSettingsController(ObjectMapper mapper) { this.mapper = mapper; client = new OpenAiCompatibleClient(mapper); }
    public record Models(List<String> models) { }
    public record TestResult(boolean success, String message, long elapsedMillis, DecisionMode decisionMode, TokenBudgetReport budget) { }
    private void requireHeader(String header) {
        if (!"1".equals(header)) throw new Forbidden();
    }
    private static final class Forbidden extends RuntimeException { }

    @PostMapping("/models")
    public ResponseEntity<Models> models(@RequestBody ModelConnection connection,
            @RequestHeader(value = "X-Werewolf-AI", required = false) String header) {
        requireHeader(header);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Models(client.listModels(connection)));
    }

    @PostMapping("/test")
    public ResponseEntity<TestResult> test(@RequestBody LlmConfig config,
            @RequestHeader(value = "X-Werewolf-AI", required = false) String header) {
        requireHeader(header);
        long started = System.nanoTime();
        // 只发一次请求，沿用该配置的参数和输出模式，不自动纠错、重试或切换模式。
        LlmClient.ChatResult result = config.decisionMode().usesTools()
                ? client.chatWithTools(config, "这是连接测试，请仅调用 connection_test 工具，参数 status 必须为 ok。", List.of(testTool(config)))
                : client.chatWithUsage(config, "这是连接测试，请只回复 OK。");
        var budget = TokenBudgetReport.from(config, result);
        if (result.error() != null)
            return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore()).body(new TestResult(false,
                    "模型服务已响应，但当前参数未产生可用回复：" + result.error(), elapsed(started), config.decisionMode(), budget));
        boolean verified = !config.decisionMode().usesTools() || validTool(result.toolCalls());
        return ResponseEntity.status(verified ? HttpStatus.OK : HttpStatus.UNPROCESSABLE_ENTITY).cacheControl(CacheControl.noStore())
                .body(new TestResult(verified, verified
                        ? config.decisionMode().usesTools() ? "连接成功，当前工具调用模式测试通过。" : "连接成功，已收到有效文本回复。"
                        : "模型服务已响应，但未返回合法的测试工具调用，请检查工具模式或服务兼容性。", elapsed(started), config.decisionMode(), budget));
    }
    private long elapsed(long started) { return (System.nanoTime() - started) / 1_000_000; }
    private Map<String, Object> testTool(LlmConfig config) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "connection_test"); function.put("description", "只验证连接，不执行任何游戏行动");
        function.put("parameters", Map.of("type", "object", "properties", Map.of("status", Map.of("type", "string", "enum", List.of("ok"))),
                "required", List.of("status"), "additionalProperties", false));
        if (config.decisionMode() == DecisionMode.TOOLS_STRICT) function.put("strict", true);
        return Map.of("type", "function", "function", function);
    }
    private boolean validTool(List<LlmClient.ToolCall> calls) {
        if (calls.size() != 1 || !"function".equals(calls.getFirst().type()) || !"connection_test".equals(calls.getFirst().name())) return false;
        String arguments = calls.getFirst().arguments();
        if (arguments == null || arguments.length() > 1000) return false;
        try {
            JsonNode value = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(arguments);
            return value != null && value.isObject() && value.size() == 1 && value.path("status").isTextual() && value.path("status").textValue().equals("ok");
        } catch (java.io.IOException e) { return false; }
    }
    @ExceptionHandler(Forbidden.class)
    public ResponseEntity<Map<String, Object>> forbidden() { return error(HttpStatus.FORBIDDEN, "请通过本地 AI 设置页面操作", "FORBIDDEN", null); }
    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> invalid() {
        return error(HttpStatus.BAD_REQUEST, "配置格式无效，请检查服务根地址、模型、参数范围及密钥；带密钥的远程服务须使用 HTTPS。", "INVALID_CONFIG", null);
    }
    @ExceptionHandler(ModelRequestException.class)
    public ResponseEntity<Map<String, Object>> modelError(ModelRequestException e) {
        String message = e.httpStatus() != null && Set.of(401, 403).contains(e.httpStatus())
                ? "模型服务认证或权限校验失败，请检查 API Key 与模型访问权限。"
                : e.httpStatus() != null && e.httpStatus() == 404
                    ? "模型接口或模型不存在，请检查 Base URL 是否为兼容服务根地址；服务不支持模型列表时可手动填写 Model。"
                    : e.getMessage();
        return error(e.code() == Code.TIMEOUT ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY, message, e.code().name(), e.httpStatus());
    }
    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String message, String code, Integer remoteStatus) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false); body.put("error", message); body.put("code", code); body.put("httpStatus", remoteStatus);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }
}
