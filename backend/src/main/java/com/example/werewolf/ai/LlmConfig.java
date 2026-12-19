package com.example.werewolf.ai;

/** 单次模型连接参数；API Key 不进入 GameView 或事件日志。 */
public record LlmConfig(String baseUrl, String apiKey, String model, double temperature, int maxTokens,
                        DecisionMode decisionMode, Integer requestTimeoutSeconds, TokenLimitParameter tokenLimitParameter,
                        Boolean enableThinking, ToolChoiceMode toolChoiceMode, ThinkingStyle thinkingStyle,
                        ReasoningEffort reasoningEffort, TokenBudgetScope tokenBudgetScope) {
    public LlmConfig(String baseUrl, String apiKey, String model, double temperature, int maxTokens,
                     DecisionMode decisionMode, Integer requestTimeoutSeconds, TokenLimitParameter tokenLimitParameter,
                     Boolean enableThinking, ToolChoiceMode toolChoiceMode) {
        this(baseUrl, apiKey, model, temperature, maxTokens, decisionMode, requestTimeoutSeconds, tokenLimitParameter,
                enableThinking, toolChoiceMode, ThinkingStyle.ENABLE_THINKING, null, TokenBudgetScope.UNKNOWN);
    }
    /** 旧配置不发送服务特有的思考参数，保持已有接口兼容。 */
    public LlmConfig(String baseUrl, String apiKey, String model, double temperature, int maxTokens,
                     DecisionMode decisionMode, Integer requestTimeoutSeconds, TokenLimitParameter tokenLimitParameter) {
        this(baseUrl, apiKey, model, temperature, maxTokens, decisionMode, requestTimeoutSeconds, tokenLimitParameter, null, ToolChoiceMode.REQUIRED);
    }
    public LlmConfig(String baseUrl, String apiKey, String model, double temperature, int maxTokens, DecisionMode decisionMode) {
        this(baseUrl, apiKey, model, temperature, maxTokens, decisionMode, 45, TokenLimitParameter.MAX_TOKENS);
    }
    /** 旧调用和未提供模式的请求继续使用 JSON。 */
    public LlmConfig(String baseUrl, String apiKey, String model, double temperature, int maxTokens) {
        this(baseUrl, apiKey, model, temperature, maxTokens, DecisionMode.JSON);
    }
    public LlmConfig {
        decisionMode = decisionMode == null ? DecisionMode.JSON : decisionMode;
        // 未提供的新字段按旧行为兼容；前端新建对局可显式选择更长的等待时间。
        requestTimeoutSeconds = requestTimeoutSeconds == null ? 45 : requestTimeoutSeconds;
        tokenLimitParameter = tokenLimitParameter == null ? TokenLimitParameter.MAX_TOKENS : tokenLimitParameter;
        toolChoiceMode = toolChoiceMode == null ? ToolChoiceMode.REQUIRED : toolChoiceMode;
        thinkingStyle = thinkingStyle == null ? ThinkingStyle.ENABLE_THINKING : thinkingStyle;
        tokenBudgetScope = tokenBudgetScope == null ? TokenBudgetScope.UNKNOWN : tokenBudgetScope;
        if (requestTimeoutSeconds < 10 || requestTimeoutSeconds > 180)
            throw new IllegalArgumentException("请求超时须为 10 至 180 秒");
        if (baseUrl == null || baseUrl.isBlank() || model == null || model.isBlank() || model.length() > 300)
            throw new IllegalArgumentException("Base URL and model are required");
        if (Double.isNaN(temperature) || temperature < 0 || temperature > 2 || maxTokens < 1 || maxTokens > 8192)
            throw new IllegalArgumentException("Invalid model parameters");
        var connection = new ModelConnection(baseUrl, apiKey);
        baseUrl = connection.baseUrl(); apiKey = connection.apiKey();
    }
}
