package com.example.werewolf.ai;

import com.example.werewolf.agent.DecisionDiagnostic;

/** 只记录请求上限和服务用量数字，不读取 reasoning_content，不把单次测试当成语义认证。 */
public record TokenBudgetReport(TokenLimitParameter parameter, TokenBudgetScope scope, int configuredLimit,
                                Long completionTokens, Long reasoningTokens, Long estimatedAnswerTokens,
                                Observation observation, Boolean thinkingRequested, ReasoningEffort reasoningEffort) {
    public enum Observation { REASONING_ONLY_TRUNCATED, OUTPUT_TRUNCATED, COMPLETE, USAGE_UNAVAILABLE }
    public TokenBudgetReport {
        if (parameter == null || scope == null || configuredLimit < 1 || configuredLimit > 8192 || observation == null)
            throw new IllegalArgumentException("预算诊断配置无效");
        for (Long number : new Long[]{completionTokens, reasoningTokens, estimatedAnswerTokens})
            if (number != null && (number < 0 || number > 1_000_000_000_000L)) throw new IllegalArgumentException("预算诊断用量无效");
        if (completionTokens != null && reasoningTokens != null && reasoningTokens > completionTokens)
            throw new IllegalArgumentException("推理用量大于报告输出");
    }
    public static TokenBudgetReport from(LlmConfig config, LlmClient.ChatResult reply) {
        Long completion = reply == null ? null : reply.completionTokens();
        Long reasoning = reply == null || reply.metadata() == null ? null : reply.metadata().reasoningTokens();
        if (completion == null || reasoning != null && reasoning > completion) reasoning = null;
        Long answer = completion != null && reasoning != null ? completion - reasoning : null;
        boolean truncated = reply != null && reply.metadata() != null && reply.metadata().finishReason() == DecisionDiagnostic.FinishReason.LENGTH;
        Observation observation = truncated ? reasoning != null && reasoning > 0 && answer != null && answer == 0
                ? Observation.REASONING_ONLY_TRUNCATED : Observation.OUTPUT_TRUNCATED
                : completion == null ? Observation.USAGE_UNAVAILABLE : Observation.COMPLETE;
        return new TokenBudgetReport(config.tokenLimitParameter(), config.tokenBudgetScope(), config.maxTokens(),
                completion, reasoning, answer, observation, config.enableThinking(), config.reasoningEffort());
    }
    public boolean reportedAboveConfigured() {
        Long comparable = scope == TokenBudgetScope.ANSWER_ONLY ? estimatedAnswerTokens : completionTokens;
        return comparable != null && comparable > configuredLimit;
    }
}
