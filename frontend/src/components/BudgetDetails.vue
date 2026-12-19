<script setup lang="ts">
import { budgetScopeName, type TokenBudgetReport } from "../budget";
defineProps<{ budget?: TokenBudgetReport | null }>();
</script>
<template>
  <div v-if="budget" class="budget-details">
    <p>
      请求字段
      {{
        budget.parameter === "MAX_TOKENS"
          ? "max_tokens"
          : "max_completion_tokens"
      }}
      · 上限 {{ budget.configuredLimit }} Token<br />
      用户指定计量口径：{{ budgetScopeName[budget.scope] }}
    </p>
    <p>
      服务报告输出：{{ budget.completionTokens ?? "未知" }} · 推理：{{
        budget.reasoningTokens ?? "未知"
      }}
      · 按用量相减的答案估计：{{ budget.estimatedAnswerTokens ?? "未知" }}
    </p>
    <p
      v-if="budget.observation === 'REASONING_ONLY_TRUNCATED'"
      class="budget-warning"
    >
      已截断：服务报告的输出全部用于推理，没有留下可用答案。HTTP 200
      不代表动作成功。不要用相同预算无限重试。
    </p>
    <p
      v-else-if="budget.observation === 'OUTPUT_TRUNCATED'"
      class="budget-warning"
    >
      输出已截断，不能执行不完整动作；请核对输出上限、思考设置及上下文限制。
    </p>
    <p
      v-if="
        budget.thinkingRequested === false && (budget.reasoningTokens ?? 0) > 0
      "
      class="budget-warning"
    >
      已请求关闭思考，但服务仍报告推理用量；当前网关可能未采用该参数格式。
    </p>
    <p>
      这里只报告本次观察，不保证服务兑现上限或支持预留答案预算；计量缺失时不推测。降低推理或关闭思考仅在服务支持时有效。
    </p>
  </div>
</template>
<style scoped>
.budget-details {
  margin: 10px 0;
  padding: 10px;
  border: 1px solid #ffffff20;
  border-radius: 5px;
  overflow-wrap: anywhere;
  font-size: 12px;
  line-height: 1.8;
  color: #b7c1c9;
}
.budget-warning {
  color: #edb07a;
}
</style>
