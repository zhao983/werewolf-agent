<script setup lang="ts">
import type { ModelSpec } from "../experiments";
defineProps<{ models: Record<string, ModelSpec> }>();
</script>
<template>
  <details v-if="Object.keys(models).length" class="player-models">
    <summary>各玩家模型配置（仅供用户查看）</summary>
    <div v-for="(model, id) in models" :key="id" class="player-model">
      <strong>{{ id }} · {{ model.model }}</strong>
      <p>
        思考参数 {{ model.thinkingStyle ?? "ENABLE_THINKING" }} · 推理强度
        {{ model.reasoningEffort ?? "服务默认" }} · 预算口径
        {{ model.tokenBudgetScope ?? "UNKNOWN" }}
      </p>
      <p>
        temperature {{ model.temperature }} · maxTokens {{ model.maxTokens }} ·
        {{ model.decisionMode ?? "JSON" }} · 超时
        {{ model.requestTimeoutSeconds ?? 45 }} 秒
      </p>
      <p>
        {{ model.tokenLimitParameter ?? "MAX_TOKENS" }} · 思考
        {{
          model.enableThinking == null
            ? "服务默认"
            : model.enableThinking
              ? "开启"
              : "关闭"
        }}
        · 工具选择 {{ model.toolChoiceMode ?? "REQUIRED" }}
      </p>
    </div>
    <p>连接地址和 API Key 不写入存档，也不提供给其他 Agent。</p>
  </details>
</template>
<style scoped>
.player-models {
  margin: 16px 0;
  color: #b7c1c9;
  font-size: 12px;
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
  color: #c5aa76;
}
.player-model {
  padding: 12px 0;
  border-bottom: 1px solid #ffffff12;
}
p {
  line-height: 1.7;
  margin: 6px 0;
}
</style>
