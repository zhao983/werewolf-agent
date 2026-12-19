package com.example.werewolf.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import com.example.werewolf.agent.DecisionDiagnostic;
import com.example.werewolf.agent.DecisionDiagnostic.Code;

/** 由后端发送 Chat Completions 请求，避免浏览器直连模型服务泄露密钥。 */
public final class OpenAiCompatibleClient implements LlmClient {
    static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public OpenAiCompatibleClient(ObjectMapper mapper) { this.mapper = mapper; }

    /** 只返回模型编号；不转发供应商的元数据、异常正文或连接凭据。 */
    public List<String> listModels(ModelConnection connection) {
        Integer status = null;
        try {
            var builder = HttpRequest.newBuilder(URI.create(connection.baseUrl().replaceAll("/+$", "") + "/models"))
                    .timeout(Duration.ofSeconds(20)).header("Accept", "application/json").GET();
            if (!connection.apiKey().isBlank()) builder.header("Authorization", "Bearer " + connection.apiKey());
            var response = http.send(builder.build(), info -> boundedBody());
            status = response.statusCode();
            if (status < 200 || status >= 300)
                throw new ModelRequestException(Code.HTTP_ERROR, status, "模型列表接口返回 HTTP " + status);
            JsonNode root = mapper.readTree(response.body());
            if (root == null || !root.path("data").isArray() || root.path("data").size() > 10_000)
                throw new ModelRequestException(Code.RESPONSE_ERROR, status, "模型列表格式不兼容：需要 data 数组，可继续手动填写 Model");
            var models = new java.util.TreeSet<String>();
            for (JsonNode model : root.path("data")) {
                JsonNode id = model.path("id");
                if (!id.isTextual() || id.textValue().isBlank() || id.textValue().length() > 300)
                    throw new ModelRequestException(Code.RESPONSE_ERROR, status, "模型列表包含无效编号，可继续手动填写 Model");
                models.add(id.textValue());
            }
            return List.copyOf(models);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ModelRequestException(Code.TIMEOUT, null, "获取模型列表超时，请检查服务地址与网络");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelRequestException(Code.INTERRUPTED, null, "获取模型列表被中断");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ModelRequestException(Code.RESPONSE_ERROR, status, "模型列表接口响应不是有效 JSON，可继续手动填写 Model");
        } catch (java.io.IOException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) if (cause instanceof ResponseTooLarge)
                throw new ModelRequestException(Code.RESPONSE_ERROR, status, "模型列表超过 2 MB，已停止接收，可手动填写 Model");
            throw new ModelRequestException(Code.NETWORK_ERROR, null, "获取模型列表失败，请检查服务地址与网络");
        } catch (ModelRequestException e) { throw e; }
        catch (RuntimeException e) {
            throw new ModelRequestException(Code.CLIENT_ERROR, null, "无法获取模型列表，请检查连接设置");
        }
    }

    @Override
    public String chat(LlmConfig config, String prompt) {
        ChatResult result = chatWithUsage(config, prompt);
        if (result.error() != null) throw new IllegalStateException(result.error());
        return result.content();
    }

    @Override
    public ChatResult chatWithUsage(LlmConfig config, String prompt) {
        return request(config, prompt, null);
    }

    @Override
    public ChatResult chatWithTools(LlmConfig config, String prompt, List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) throw new IllegalArgumentException("当前阶段没有可调用工具");
        return request(config, prompt, tools);
    }

    private ChatResult request(LlmConfig config, String prompt, List<Map<String, Object>> tools) {
        Integer receivedStatus = null;
        try {
            String url = config.baseUrl().replaceAll("/+$", "") + "/chat/completions";
            Map<String, Object> payload = new LinkedHashMap<>(Map.of(
                    "model", config.model(), "temperature", config.temperature(),
                    config.tokenLimitParameter().field(), config.maxTokens(), "messages", List.of(Map.of("role", "user", "content", prompt))));
            // 显式选择才发送非标准参数；不根据模型名称猜测第三方接口支持情况。
            if (config.enableThinking() != null) {
                if (config.thinkingStyle() == ThinkingStyle.THINKING_OBJECT)
                    payload.put("thinking", Map.of("type", config.enableThinking() ? "enabled" : "disabled"));
                else payload.put("enable_thinking", config.enableThinking());
            }
            if (config.reasoningEffort() != null) payload.put("reasoning_effort", config.reasoningEffort().name().toLowerCase(java.util.Locale.ROOT));
            if (tools != null) {
                payload.put("tools", tools);
                // Qwen 等服务不保证支持 required。关闭思考且只有一个工具时，可指定该工具；多工具用 auto。
                Object choice = config.toolChoiceMode() == ToolChoiceMode.REQUIRED ? "required"
                        : tools.size() == 1 && Boolean.FALSE.equals(config.enableThinking())
                        ? Map.of("type", "function", "function", Map.of("name", ((Map<?, ?>) tools.getFirst().get("function")).get("name"))) : "auto";
                payload.put("tool_choice", choice);
                payload.put("parallel_tool_calls", false);
            }
            String body = mapper.writeValueAsString(payload);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
                    .header("Content-Type", "application/json");
            if (config.apiKey() != null && !config.apiKey().isBlank())
                builder.header("Authorization", "Bearer " + config.apiKey());
            HttpResponse<String> response = http.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    info -> boundedBody());
            receivedStatus = response.statusCode();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String hint = tools != null && (response.statusCode() == 400 || response.statusCode() == 422)
                        ? "；请确认服务支持 tools/tool_choice 及所选模式；可改用普通工具或 JSON 模式后新建对局" : "";
                // 不回显远端错误正文，避免密钥或私有提示被第三方服务带回页面。
                throw new ModelRequestException(Code.HTTP_ERROR, response.statusCode(), "Model API returned HTTP " + response.statusCode() + hint);
            }
            JsonNode root = mapper.readTree(response.body());
            if (root == null || !root.path("choices").isArray() || root.path("choices").isEmpty()
                    || !root.path("choices").path(0).path("message").isObject())
                throw new ModelRequestException(Code.RESPONSE_ERROR, receivedStatus, "模型接口缺少 choices 或 message，不能作为行动响应");
            JsonNode choice = root.path("choices").path(0);
            JsonNode content = choice.path("message").path("content");
            JsonNode usage = root.path("usage");
            List<ToolCall> calls = new ArrayList<>();
            if (tools != null) {
                JsonNode raw = choice.path("message").path("tool_calls");
                if (raw.isArray()) {
                    for (JsonNode call : raw) {
                        JsonNode function = call.path("function");
                        calls.add(new ToolCall(text(call.path("type")), text(function.path("name")), text(function.path("arguments"))));
                    }
                } else if (!raw.isMissingNode() && !raw.isNull()) {
                    calls.add(new ToolCall(null, null, null)); // 交给 Agent 记录非法回复并纠正。
                }
            }
            String problem = null;
            // 推理模型可能耗尽输出额度而没有生成最终消息，此时给出可操作的错误原因。
            if ("length".equals(choice.path("finish_reason").asText()))
                problem = "模型输出被截断（Max Tokens）；请核对输出预算与思考设置，不会自动追加请求或执行残缺动作";
            else if (tools == null && (!content.isTextual() || content.asText().isBlank()))
                problem = "模型接口未返回可读取的消息内容";
            // 工具回复允许 content=null；缺失工具调用属于非法回复，由 Agent 最多纠正一次。
            // 空回复同样可能已经消耗 token，因此把 usage 与安全错误一起交给统计层。
            Long completion = tokenCount(usage.path("completion_tokens"));
            Long reasoning = tokenCount(usage.path("completion_tokens_details").path("reasoning_tokens"));
            if (completion != null && reasoning != null && reasoning > completion) reasoning = null;
            return new ChatResult(content.isTextual() ? content.asText() : null, tokenCount(usage.path("prompt_tokens")),
                    completion, tokenCount(usage.path("total_tokens")), problem, calls,
                    new ResponseMetadata(response.statusCode(), DecisionDiagnostic.finish(text(choice.path("finish_reason"))),
                            reasoning));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ModelRequestException(Code.TIMEOUT, null, "模型请求超过 " + config.requestTimeoutSeconds() + " 秒，请检查服务或调整 AI 设置中的请求超时后新建对局");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelRequestException(Code.INTERRUPTED, null, "模型请求被中断");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ModelRequestException(Code.RESPONSE_ERROR, receivedStatus, "模型接口响应不是有效 JSON");
        } catch (java.io.IOException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause())
                if (cause instanceof ResponseTooLarge)
                    throw new ModelRequestException(Code.RESPONSE_ERROR, receivedStatus, "模型响应超过 2 MB，已停止接收；请缩短输出后再试");
            throw new ModelRequestException(Code.NETWORK_ERROR, null, "模型连接失败，请检查服务地址与网络");
        } catch (Exception e) {
            if (e instanceof IllegalStateException state) throw state;
            throw new ModelRequestException(Code.CLIENT_ERROR, null, "模型请求未能完成，请检查连接设置");
        }
    }

    /** 在接收过程中限制字节数，不能等无限响应全部进入内存后才判断大小。 */
    private HttpResponse.BodySubscriber<String> boundedBody() {
        var body = HttpResponse.BodySubscribers.ofString(java.nio.charset.StandardCharsets.UTF_8);
        return new HttpResponse.BodySubscriber<>() {
            private java.util.concurrent.Flow.Subscription subscription;
            private long bytes;
            private boolean finished;
            public java.util.concurrent.CompletionStage<String> getBody() { return body.getBody(); }
            public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                subscription = value; body.onSubscribe(value);
            }
            public void onNext(List<java.nio.ByteBuffer> chunks) {
                if (finished) return;
                bytes += chunks.stream().mapToLong(java.nio.ByteBuffer::remaining).sum();
                if (bytes > MAX_RESPONSE_BYTES) {
                    finished = true;
                    subscription.cancel();
                    body.onError(new ResponseTooLarge());
                } else body.onNext(chunks);
            }
            public void onError(Throwable error) {
                if (!finished) { finished = true; body.onError(error); }
            }
            public void onComplete() {
                if (!finished) { finished = true; body.onComplete(); }
            }
        };
    }
    private static final class ResponseTooLarge extends java.io.IOException { }

    private String text(JsonNode node) { return node.isTextual() ? node.asText() : null; }

    /** 兼容接口可能没有 usage；缺失和非法数值不作为零消耗处理。 */
    private Long tokenCount(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue() : null;
    }
}
