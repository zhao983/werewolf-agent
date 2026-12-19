<script setup lang="ts">
import { computed } from "vue";
import { phaseName } from "../types";
import type { MemoryRun, MemorySnapshot } from "../memory";
const props = defineProps<{
  memory?: MemoryRun | null;
  selectedPlayerId?: string;
  cursor: number;
  live?: boolean;
}>();
const statusName: Record<string, string> = {
  UPDATED: "判断已更新",
  NO_UPDATE: "本次未提交新判断",
  UNCHANGED: "行动前输入",
  IGNORED_INVALID: "记忆更新无效，已忽略，合法行动照常执行",
};
const sourceName = {
  PUBLIC: "裁判公开事实",
  PRIVATE: "本人私有线索",
  OWN_ACTION: "本人成功行动",
  CLAIM: "玩家说法，未经证实",
};
const snapshots = computed(() => {
  const latest = new Map<string, MemorySnapshot>();
  for (const snapshot of props.memory?.snapshots ?? []) {
    if (!props.live && snapshot.eventIndex > props.cursor) continue;
    if (
      props.selectedPlayerId &&
      props.selectedPlayerId !== "all" &&
      snapshot.playerId !== props.selectedPlayerId
    )
      continue;
    latest.set(snapshot.playerId, snapshot);
  }
  return [...latest.values()].sort(
    (a, b) => Number(a.playerId.slice(6)) - Number(b.playerId.slice(6)),
  );
});
</script>
<template>
  <details class="memory-panel">
    <summary>局内结构化 Memory（仅供用户查看）</summary>
    <p>
      每名玩家只读取自己的记忆。下方按回放位置展示最近快照；置信度是模型主观估计，不是系统认定的身份或准确率。
    </p>
    <p v-if="!memory">
      此旧记录未保存局内 Memory，无法从完整身份或观战内容补造。
    </p>
    <p v-else-if="memory.mode === 'NONE'">
      本局已关闭结构化 Memory；基础裁判事实和个人行动上下文仍会提供给 Agent。
    </p>
    <template v-else>
      <p v-if="memory.discardedSnapshots">
        已裁剪
        {{
          memory.discardedSnapshots
        }}
        个较早快照，部分早期位置可能没有记忆记录。
      </p>
      <p v-if="!snapshots.length">
        当前位置暂无该玩家的记忆。LLM 玩家首次行动时生成，随机和规则 Agent
        不使用此功能。
      </p>
      <article
        v-for="snapshot in snapshots"
        :key="snapshot.playerId"
        class="memory-snapshot"
      >
        <h3>
          {{ snapshot.playerId }} · 第 {{ snapshot.day }} 天 ·
          {{ phaseName[snapshot.phase] ?? snapshot.phase }}
        </h3>
        <p>
          行动 #{{ snapshot.actionSequence }} ·
          {{ snapshot.stage === "INPUT" ? "行动前输入" : "行动提交后" }} ·
          {{ statusName[snapshot.updateStatus] ?? snapshot.updateStatus }}
        </p>
        <p>
          当时存活：{{ snapshot.alivePlayerIds.join("、") }}<br />当时出局：{{
            snapshot.deadPlayerIds.join("、") || "无"
          }}
        </p>
        <p v-if="snapshot.antidoteAvailable !== null">
          本人药剂：解药{{ snapshot.antidoteAvailable ? "可用" : "已用" }} ·
          毒药{{ snapshot.poisonAvailable ? "可用" : "已用" }}
        </p>
        <h4>模型局势摘要（推测）</h4>
        <p>{{ snapshot.summary || "模型尚未提交局势摘要。" }}</p>
        <h4>身份判断与证据（推测）</h4>
        <p v-if="!snapshot.beliefs.length">暂无带证据的判断。</p>
        <div
          v-for="belief in snapshot.beliefs"
          :key="belief.targetPlayerId"
          class="memory-belief"
        >
          <strong
            >{{ belief.targetPlayerId }} ·
            {{
              belief.alignment === "WEREWOLF"
                ? "疑似狼人"
                : belief.alignment === "GOOD"
                  ? "倾向好人"
                  : "未知"
            }}
            · 主观置信度 {{ Math.round(belief.confidence * 100) }}%</strong
          >
          <p>{{ belief.reason }}</p>
          <ul>
            <li v-for="id in belief.evidenceIds" :key="id">
              {{ id }}：{{
                snapshot.facts.find((f) => f.id === id)?.text ?? "证据未保留"
              }}
            </li>
          </ul>
        </div>
        <details class="memory-facts">
          <summary>
            可见事实与玩家说法（{{ snapshot.facts.length }} 条）
          </summary>
          <div
            v-for="fact in snapshot.facts"
            :key="fact.id"
            class="memory-fact"
            :class="{ claim: fact.source === 'CLAIM' }"
          >
            <small
              >{{ fact.id }} · 第 {{ fact.day }} 天 ·
              {{ sourceName[fact.source] }}</small
            >
            <p>{{ fact.text }}</p>
          </div>
        </details>
      </article>
    </template>
  </details>
</template>
<style scoped>
.memory-panel {
  margin: 18px 0;
  padding: 14px;
  border: 1px solid #ffffff20;
  border-radius: 6px;
  font-size: 12px;
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
  color: #c5aa76;
}
p,
li {
  color: #acb9bf;
  line-height: 1.8;
  white-space: pre-wrap;
}
.memory-snapshot {
  border-top: 1px solid #ffffff18;
  margin-top: 14px;
  padding-top: 8px;
}
h3,
h4 {
  color: #e0d5bd;
  font-size: 12px;
}
.memory-belief,
.memory-fact {
  padding: 8px;
  margin: 8px 0;
  background: #ffffff05;
  border-radius: 4px;
}
.claim {
  border-left: 2px solid #be9a5c;
}
.memory-facts {
  margin: 12px 0;
}
ul {
  padding-left: 20px;
}
</style>
