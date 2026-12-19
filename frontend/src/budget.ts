export interface TokenBudgetReport {
  parameter: "MAX_TOKENS" | "MAX_COMPLETION_TOKENS";
  scope: "UNKNOWN" | "TOTAL_OUTPUT" | "ANSWER_ONLY";
  configuredLimit: number;
  completionTokens: number | null;
  reasoningTokens: number | null;
  estimatedAnswerTokens: number | null;
  observation: string;
  thinkingRequested: boolean | null;
  reasoningEffort: string | null;
}
export const budgetScopeName = {
  UNKNOWN: "未知（由服务决定）",
  TOTAL_OUTPUT: "总输出：推理 + 答案",
  ANSWER_ONLY: "仅答案（须服务明确支持）",
};
