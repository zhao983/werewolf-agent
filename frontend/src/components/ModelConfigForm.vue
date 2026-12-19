<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import axios from "axios";
import type { LlmConfig } from "../types";
import BudgetDetails from "./BudgetDetails.vue";
import { budgetScopeName, type TokenBudgetReport } from "../budget";
import {
  CONNECTION_HISTORY_KEY,
  readConnectionHistory,
  rememberConnection,
  forgetConnection,
  clearConnectionHistory,
  maskedKey,
  type SavedConnection,
} from "../connectionHistory";
const props = defineProps<{ config: LlmConfig; title: string }>();
const initialHistory = readConnectionHistory();
const savedConnections = ref<SavedConnection[]>(initialHistory.entries);
const historyError = ref(initialHistory.error);
const selectedConnection = ref("");
function syncHistorySelection() {
  selectedConnection.value =
    savedConnections.value.find(
      (entry) =>
        entry.baseUrl === props.config.baseUrl.trim().replace(/\/+$/, "") &&
        entry.apiKey === props.config.apiKey.trim(),
    )?.id ?? "";
}
watch(
  () => [
    props.config,
    props.config.baseUrl,
    props.config.apiKey,
    savedConnections.value,
  ],
  syncHistorySelection,
  { immediate: true, flush: "sync" },
);
function updateHistory(result: ReturnType<typeof readConnectionHistory>) {
  savedConnections.value = result.entries;
  historyError.value = result.error;
}
function chooseConnection(id: string) {
  const entry = savedConnections.value.find((item) => item.id === id);
  if (!entry) return;
  // 只填充当前对象的 URL 和密钥，不改变模型、参数或任何已创建对局。
  props.config.baseUrl = entry.baseUrl;
  props.config.apiKey = entry.apiKey;
  selectedConnection.value = entry.id;
}
function onHistoryChanged(event: StorageEvent) {
  if (event.key === CONNECTION_HISTORY_KEY || event.key === null)
    updateHistory(readConnectionHistory());
}
window.addEventListener("storage", onHistoryChanged);
const models = ref<string[]>([]);
const modelSearch = ref("");
const modelNotice = ref("");
const modelError = ref("");
const loadingModels = ref(false);
const testing = ref(false);
const testResult = ref<{
  budget?: TokenBudgetReport | null;
  success: boolean;
  message: string;
  elapsedMillis?: number;
} | null>(null);
const filteredModels = computed(() =>
  models.value.filter((id) =>
    id.toLowerCase().includes(modelSearch.value.trim().toLowerCase()),
  ),
);
let modelRequest = 0,
  testRequest = 0;
let modelAbort: AbortController | undefined,
  testAbort: AbortController | undefined;
const headers = { "X-Werewolf-AI": "1" };

/** 修改连接、切换座位或离开页面时废弃旧响应，不能将其他配置的结果写入当前表单。 */
function clearModels() {
  modelRequest++;
  modelAbort?.abort();
  modelAbort = undefined;
  loadingModels.value = false;
  models.value = [];
  modelSearch.value = "";
  modelNotice.value = "";
  modelError.value = "";
}
function clearTest() {
  testRequest++;
  testAbort?.abort();
  testAbort = undefined;
  testing.value = false;
  testResult.value = null;
}
watch(
  () => [props.config, props.config.baseUrl, props.config.apiKey],
  clearModels,
  { flush: "sync" },
);
watch(() => [props.config, ...Object.values(props.config)], clearTest, {
  flush: "sync",
});
onBeforeUnmount(() => {
  window.removeEventListener("storage", onHistoryChanged);
  clearModels();
  clearTest();
});

function errorMessage(error: unknown, fallback: string): string {
  return axios.isAxiosError(error)
    ? error.response?.data?.error || error.response?.data?.message || fallback
    : fallback;
}
async function loadModels() {
  if (loadingModels.value || testing.value || !props.config.baseUrl.trim())
    return;
  const request = ++modelRequest;
  const abort = new AbortController();
  modelAbort = abort;
  loadingModels.value = true;
  modelError.value = "";
  modelNotice.value = "";
  const connection = {
    baseUrl: props.config.baseUrl,
    apiKey: props.config.apiKey,
  };
  try {
    const result = await axios.post<{ models: string[] }>(
      "/api/ai/models",
      connection,
      { headers, signal: abort.signal },
    );
    if (request !== modelRequest) return;
    if (
      !Array.isArray(result.data.models) ||
      !result.data.models.every((id) => typeof id === "string" && id.length > 0)
    )
      throw new Error("invalid model list");
    models.value = result.data.models;
    modelSearch.value = "";
    modelNotice.value = models.value.length
      ? `获取到 ${models.value.length} 个模型，请从列表选择。`
      : "服务未返回可用模型，可继续手动填写 Model。";
    // 只有当前请求成功且确有可用模型时才保存；失败、空列表和已废弃响应均不能写入。
    if (models.value.length)
      updateHistory(rememberConnection(connection.baseUrl, connection.apiKey));
    // 获取列表不自动改写已选择的模型，避免悄悄改变实验配置。
  } catch (error) {
    if (request === modelRequest && !axios.isCancel(error)) {
      models.value = [];
      modelError.value = errorMessage(
        error,
        "获取模型列表失败，可继续手动填写 Model。",
      );
    }
  } finally {
    if (request === modelRequest) {
      loadingModels.value = false;
      modelAbort = undefined;
    }
  }
}
async function testConnection() {
  if (
    testing.value ||
    loadingModels.value ||
    !props.config.baseUrl.trim() ||
    !props.config.model.trim()
  )
    return;
  const request = ++testRequest;
  const abort = new AbortController();
  testAbort = abort;
  testing.value = true;
  testResult.value = null;
  try {
    const result = await axios.post(
      "/api/ai/test",
      { ...props.config },
      { headers, signal: abort.signal },
    );
    if (request === testRequest) testResult.value = result.data;
  } catch (error) {
    if (request === testRequest && !axios.isCancel(error)) {
      const elapsed = axios.isAxiosError(error)
        ? error.response?.data?.elapsedMillis
        : undefined;
      testResult.value = {
        budget: axios.isAxiosError(error) ? error.response?.data?.budget : null,
        success: false,
        message: errorMessage(error, "连接测试失败，请检查服务地址与网络。"),
        elapsedMillis: elapsed,
      };
    }
  } finally {
    if (request === testRequest) {
      testing.value = false;
      testAbort = undefined;
    }
  }
}
/** 只修改当前选中的配置，其他座位和已创建对局均不受影响。 */
function applyQwenSettings(config: LlmConfig) {
  config.thinkingStyle = "ENABLE_THINKING";
  config.reasoningEffort = null;
  config.tokenBudgetScope = "UNKNOWN";
  config.enableThinking = false;
  config.tokenLimitParameter = "MAX_COMPLETION_TOKENS";
  config.toolChoiceMode = "AUTO";
  config.decisionMode = "TOOLS";
}
/** 只调整显式选择的思考参数，保持原输出上限，不修改已创建对局。 */
function applyDeepSeek(config: LlmConfig, thinking: boolean) {
  config.thinkingStyle = "THINKING_OBJECT";
  config.enableThinking = thinking;
  config.reasoningEffort = thinking ? "LOW" : null;
  config.tokenBudgetScope = "TOTAL_OUTPUT";
  config.tokenLimitParameter = "MAX_TOKENS";
}
</script>
<template>
  <div class="panel settings-panel">
    <span class="section-index">CONNECTION</span>
    <h2>{{ title }}</h2>
    <div class="connection-history">
      <label
        >历史连接<select
          :value="selectedConnection"
          aria-label="选择历史连接"
          @change="chooseConnection(($event.target as HTMLSelectElement).value)"
        >
          <option value="" disabled>
            {{
              savedConnections.length
                ? "选择已保存的 URL 和 API Key"
                : "暂无成功连接记录"
            }}
          </option>
          <option
            v-for="(entry, index) in savedConnections"
            :key="entry.id"
            :value="entry.id"
          >
            {{ index + 1 }}. {{ entry.baseUrl }} · {{ maskedKey(entry.apiKey) }}
          </option>
        </select></label
      >
      <div class="history-actions">
        <button
          type="button"
          class="subtle-button"
          :disabled="!selectedConnection"
          @click="updateHistory(forgetConnection(selectedConnection))"
        >
          删除此连接
        </button>
        <button
          type="button"
          class="subtle-button"
          :disabled="!savedConnections.length && !historyError"
          @click="updateHistory(clearConnectionHistory())"
        >
          清空连接历史
        </button>
      </div>
      <p class="muted">
        获取到可用模型后自动记住 URL 和 API Key，最多保留 20
        条。密钥以本地明文保存在此浏览器；历史选项隐藏密钥正文，可随时删除。选择历史只填充连接，不自动发起请求。
      </p>
      <p
        v-if="historyError"
        class="connection-error history-error"
        role="alert"
      >
        {{ historyError }}
      </p>
    </div>
    <label
      >API Base URL<input
        v-model.trim="config.baseUrl"
        placeholder="https://api.example.com/v1"
        autocomplete="off"
    /></label>
    <label
      >API Key<input
        v-model="config.apiKey"
        type="password"
        placeholder="获取模型成功后可从本机历史复用"
        autocomplete="off"
    /></label>
    <div class="model-connection-tools">
      <button
        type="button"
        class="subtle-button"
        @click="loadModels"
        :disabled="loadingModels || testing || !config.baseUrl.trim()"
      >
        {{ loadingModels ? "正在获取模型…" : "获取可用模型" }}
      </button>
      <p class="muted">
        使用上方地址和密钥读取模型列表；无密钥的本机服务可留空。列表由服务提供，不支持列表的服务仍可手动填写
        Model。
      </p>
      <p v-if="modelNotice" class="connection-notice" role="status">
        {{ modelNotice }}
      </p>
      <p v-if="modelError" class="connection-error" role="alert">
        {{ modelError }}
      </p>
      <template v-if="models.length">
        <label v-if="models.length > 15"
          >筛选模型<input
            v-model="modelSearch"
            placeholder="输入模型名称关键字"
            autocomplete="off"
        /></label>
        <label
          >可用模型<select
            :value="filteredModels.includes(config.model) ? config.model : ''"
            aria-label="选择可用模型"
            @change="config.model = ($event.target as HTMLSelectElement).value"
          >
            <option value="" disabled>请选择模型（也可在下方手动输入）</option>
            <option v-for="model in filteredModels" :key="model" :value="model">
              {{ model }}
            </option>
          </select></label
        >
        <p v-if="!filteredModels.length" class="muted">没有匹配的模型。</p>
      </template>
    </div>
    <label
      >Model<input
        v-model.trim="config.model"
        placeholder="model-name"
        autocomplete="off"
    /></label>
    <div class="model-connection-tools">
      <button
        type="button"
        class="subtle-button"
        @click="testConnection"
        :disabled="
          testing ||
          loadingModels ||
          !config.baseUrl.trim() ||
          !config.model.trim()
        "
      >
        {{ testing ? "正在测试连接…" : "测试模型连接" }}
      </button>
      <p class="muted">
        测试按当前参数和输出模式发送一次请求，可能产生少量模型费用；不创建对局。工具模式会同时验证工具调用，文本模式只验证有效文本回复。
      </p>
      <p
        v-if="testResult"
        :class="testResult.success ? 'connection-notice' : 'connection-error'"
        role="status"
      >
        {{ testResult.message
        }}<span v-if="testResult.elapsedMillis != null">
          耗时 {{ (testResult.elapsedMillis / 1000).toFixed(2) }} 秒。</span
        >
      </p>
      <BudgetDetails v-if="testResult?.budget" :budget="testResult.budget" />
      <p v-else-if="testResult" class="muted">
        当前服务未返回预算诊断，不能据此验证参数语义。
      </p>
    </div>
    <div class="settings-double">
      <label
        >Temperature<input
          v-model.number="config.temperature"
          type="number"
          min="0"
          max="2"
          step="0.1" /></label
      ><label
        >Max Tokens<input
          v-model.number="config.maxTokens"
          type="number"
          min="1"
          max="8192"
          step="100"
      /></label>
    </div>
    <div class="settings-double">
      <label
        >单次请求超时（秒）<input
          v-model.number="config.requestTimeoutSeconds"
          type="number"
          min="10"
          max="180"
          step="10"
      /></label>
      <label
        >输出额度参数<select
          v-model="config.tokenLimitParameter"
          aria-label="输出额度参数"
        >
          <option value="MAX_TOKENS">max_tokens（兼容默认）</option>
          <option value="MAX_COMPLETION_TOKENS">max_completion_tokens</option>
        </select></label
      >
    </div>
    <p class="muted">
      推理较慢的模型可延长超时。额度参数请按模型服务文档选择；部分服务使用
      max_completion_tokens 计入推理
      Token。每次最多请求两次；超时、截断和服务错误直接暂停。私有摘要过长会本地缩短，不为此追加请求。
    </p>
    <label
      >服务端思考模式<select
        v-model="config.enableThinking"
        aria-label="服务端思考模式"
      >
        <option :value="null">沿用服务默认（不发送额外参数）</option>
        <option :value="false">关闭思考（需服务支持）</option>
        <option :value="true">开启思考（需服务支持）</option>
      </select></label
    >
    <p class="muted">
      开启或关闭会按下方格式发送 enable_thinking 或
      thinking.type，仅适用于支持相应参数的服务。模型只支持思考时请选择服务默认。
    </p>
    <label
      >思考参数格式<select
        v-model="config.thinkingStyle"
        aria-label="思考参数格式"
      >
        <option value="ENABLE_THINKING">
          enable_thinking（Qwen 等兼容服务）
        </option>
        <option value="THINKING_OBJECT">
          thinking.type（DeepSeek 等兼容服务）
        </option>
      </select></label
    >
    <label
      >推理强度<select v-model="config.reasoningEffort" aria-label="推理强度">
        <option :value="null">服务默认（不发送 reasoning_effort）</option>
        <option value="LOW">low（需服务支持）</option>
        <option value="MEDIUM">medium</option>
        <option value="HIGH">high</option>
        <option value="MAX">max（仅部分服务支持）</option>
      </select></label
    >
    <label
      >预算计量口径<select
        v-model="config.tokenBudgetScope"
        aria-label="预算计量口径"
      >
        <option
          v-for="(label, value) in budgetScopeName"
          :key="value"
          :value="value"
        >
          {{ label }}
        </option>
      </select></label
    >
    <p class="muted">
      口径仅用于诊断和实验记录，不改变上限或发送额外预算参数。max_tokens
      的含义由服务决定，不能默认当成只限制答案。降低推理强度不能保证预留固定数量的答案
      Token，请先测试。
    </p>
    <div class="model-connection-tools">
      <button
        type="button"
        class="subtle-button"
        @click="applyDeepSeek(config, true)"
      >
        DeepSeek 低推理设置
      </button>
      <button
        type="button"
        class="subtle-button"
        @click="applyDeepSeek(config, false)"
      >
        DeepSeek 关闭思考设置
      </button>
      <p class="muted">
        仅用于支持 thinking.type 的服务，网关可能不转发此参数。不会提高 Max
        Tokens；仅影响新对局，测试结果中的推理用量可用于核对。
      </p>
    </div>
    <label
      >行动决策方式
      <select v-model="config.decisionMode" aria-label="行动决策方式">
        <option value="JSON">JSON 回复（兼容模式）</option>
        <option value="TOOLS">工具调用（需模型服务支持）</option>
        <option value="TOOLS_STRICT">
          工具调用 + 严格参数（需支持 strict）
        </option>
      </select>
    </label>
    <label v-if="config.decisionMode !== 'JSON'"
      >工具选择策略<select
        v-model="config.toolChoiceMode"
        aria-label="工具选择策略"
      >
        <option value="REQUIRED">强制工具（需支持 required）</option>
        <option value="AUTO">兼容选择（Qwen 等服务）</option>
      </select></label
    >
    <p v-if="config.decisionMode !== 'JSON'" class="muted">
      兼容选择在关闭思考且只提供一个工具时指定该工具，多工具时使用自动选择；后端始终拒绝缺少工具或多工具的动作。
    </p>
    <button
      type="button"
      class="subtle-button"
      @click="applyQwenSettings(config)"
    >
      应用 Qwen 稳定性设置
    </button>
    <p class="muted">
      适用于支持相关参数的 Qwen
      兼容服务：普通工具、兼容选择、关闭思考、使用包含推理的输出额度。点击后可检查上方设置，创建新对局时生效。
    </p>
    <p class="muted" v-if="config.decisionMode === 'JSON'">
      通过 JSON 选择行动；格式或动作错误时自动纠正一次。
    </p>
    <p class="muted" v-else>
      模型通过袭击、投票、查验、用药或发言工具提交行动。后端只提供本阶段合法工具与目标，每次仅接受一个工具调用。{{
        config.decisionMode === "TOOLS_STRICT"
          ? "严格模式还要求服务按参数结构生成调用。"
          : "若服务支持 strict，可选择严格参数模式进一步约束输出。"
      }}
    </p>
    <p class="muted">
      此设置在创建对局时生效。工具调用仍需后端校验；不支持工具的接口请选择
      JSON，新建对局后生效。
    </p>
    <RouterLink to="/" class="primary-button"
      >返回并选择 LLM Agent ↗</RouterLink
    >
  </div>
</template>
<style scoped>
.connection-history {
  margin: 16px 0 20px;
  border-bottom: 1px solid #ffffff15;
  padding-bottom: 14px;
  min-width: 0;
}
.connection-history select {
  min-width: 0;
  text-overflow: ellipsis;
}
.connection-history p {
  font-size: 12px;
  line-height: 1.8;
  overflow-wrap: anywhere;
}
.history-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 10px 0;
}
.model-connection-tools {
  margin: 14px 0 20px;
}
.model-connection-tools p {
  font-size: 12px;
  line-height: 1.8;
  overflow-wrap: anywhere;
}
.model-connection-tools select {
  min-width: 0;
  text-overflow: ellipsis;
}
.connection-notice {
  color: #8bc7b1;
}
.connection-error {
  color: #efa69c;
}
</style>
