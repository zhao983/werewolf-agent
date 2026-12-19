<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useLabStore } from "../store";
import ModelConfigForm from "../components/ModelConfigForm.vue";
const store = useLabStore();
const route = useRoute();
const selected = ref("default");
const llmSeats = computed(() =>
  store.agents.flatMap((type, index) => (type === "LLM" ? [index] : [])),
);
const index = computed(() => Number(selected.value.replace("player", "")) - 1);
const isSeat = computed(
  () => selected.value !== "default" && llmSeats.value.includes(index.value),
);
const independent = computed(
  () => isSeat.value && !!store.playerModels[index.value],
);
const editing = computed(() =>
  isSeat.value ? store.playerModels[index.value] : store.llm,
);
// 座位链接直达；无效、已移除或非 LLM 座位回到通用配置。
watch(
  () => [route.query.player, llmSeats.value.join(",")],
  () => {
    const requested = String(route.query.player ?? "default");
    selected.value = llmSeats.value.some((i) => requested === `player${i + 1}`)
      ? requested
      : "default";
  },
  { immediate: true },
);
</script>
<template>
  <div class="page">
    <div class="page-heading">
      <div>
        <div class="eyebrow">MODEL CONFIGURATION</div>
        <h1>AI 设置</h1>
        <p>
          按座位选择通用或独立模型。设置在创建新对局时固定，身份随机分配不会改变模型归属。
        </p>
      </div>
    </div>
    <section class="panel model-target-panel">
      <label
        >配置对象
        <select v-model="selected" aria-label="模型配置对象">
          <option value="default">通用模型（所有继承座位）</option>
          <option
            v-for="seat in llmSeats"
            :key="seat"
            :value="`player${seat + 1}`"
          >
            Player {{ seat + 1 }}
          </option>
        </select>
      </label>
      <label v-if="isSeat" class="independent-toggle">
        <input
          type="checkbox"
          :checked="independent"
          aria-label="使用独立模型配置"
          @change="
            store.useIndependentModel(
              index,
              ($event.target as HTMLInputElement).checked,
            )
          "
        />
        使用独立模型配置
      </label>
      <p v-if="isSeat" class="muted">
        {{
          independent
            ? "此座位使用下方完整独立配置；通用配置的后续修改不会影响它。"
            : "此座位当前继承通用模型。勾选后复制通用配置，可单独修改地址、密钥、模型和请求参数。"
        }}
      </p>
      <RouterLink
        v-if="isSeat && !independent"
        to="/settings"
        class="small-link"
        >编辑通用模型 →</RouterLink
      >
      <p v-if="!llmSeats.length" class="muted">
        先在总览将参赛玩家设为 LLM Agent，即可为各座位配置独立模型。
      </p>
    </section>
    <div class="settings-layout">
      <ModelConfigForm
        v-if="editing"
        :config="editing"
        :title="isSeat ? `Player ${index + 1} 独立模型` : '通用模型连接'"
      />
      <div class="panel security-panel">
        <span class="section-index">SECURITY</span>
        <h2>密钥如何使用</h2>
        <p>
          浏览器只把配置发送给本地 Spring Boot 后端。后端向模型服务发起请求，API
          Key 不会写入对局记录，也不会返回在对局接口中。
        </p>
        <p>
          带 API Key 的远程模型地址必须使用 HTTPS；本机模型地址可使用 HTTP。
        </p>
        <div class="security-flow">
          <span>Vue 页面</span><b>→</b><span>Spring Boot</span><b>→</b
          ><span>模型 API</span>
        </div>
        <p class="muted">
          成功获取到可用模型后，URL 和 API Key
          会保存在当前浏览器的连接历史中，刷新后可直接选择。
          密钥是本地明文，不进入实验存档；公共电脑上请使用后删除历史并关闭页面。已创建的对局仍由后端内存维护，选择历史不会更改它。
        </p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.model-target-panel {
  margin-bottom: 20px;
  padding: 22px;
}
.model-target-panel label {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
}
.model-target-panel select {
  max-width: 100%;
  padding: 10px;
  border-radius: 6px;
  background: #202a34;
  color: #eeeae1;
  border: 1px solid #ffffff25;
}
.independent-toggle {
  margin-top: 18px;
}
.model-target-panel p {
  line-height: 1.8;
  font-size: 12px;
}
</style>
