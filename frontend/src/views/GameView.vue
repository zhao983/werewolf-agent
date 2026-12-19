<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { experimentApi } from "../experiments";
import ObserverPanel from "../components/ObserverPanel.vue";
import PlayerModelsPanel from "../components/PlayerModelsPanel.vue";
import { useLabStore } from "../store";
import {
  phaseName,
  roleImage,
  roleName,
  type AdvanceCommand,
  type GameEvent,
  type Role,
} from "../types";

const store = useLabStore();
const route = useRoute();
const router = useRouter();
const cursor = ref(0);
const playing = ref(false);
const autoAdvancing = ref(false);
const autoNotice = ref("");
const reveal = ref(false);
const hoveredPlayerId = ref<string | null>(null);
const selectedPlayerId = ref("all");
let timer: ReturnType<typeof setInterval> | undefined;
let autoTimer: ReturnType<typeof setTimeout> | undefined;
let autoRun = 0;
const game = computed(() => store.current);
const observer = computed(() => store.observer);
// 新接口提供当前冻结配置；旧服务只依据同阶段最后失败记录显示，不从页面设置推测本局参数。
const pausedDecision = computed(() => {
  if (observer.value?.currentDecision) return observer.value.currentDecision;
  const last = observer.value?.actions
    ?.slice()
    .reverse()
    .find(
      (a) =>
        a.day === game.value?.summary.days &&
        a.phase === game.value?.summary.phase,
    );
  const model =
    last && last.status !== "VALID"
      ? observer.value?.models?.[last.playerId]
      : null;
  return last && model ? { playerId: last.playerId, model } : null;
});
const events = computed(() => game.value?.events ?? []);
const live = computed(() => game.value?.summary.result === "ONGOING");
const current = computed(() => events.value[cursor.value]);
const visibleEvents = computed(() =>
  events.value
    .slice(Math.max(0, cursor.value - 12), cursor.value + 1)
    .reverse(),
);
const isNight = computed(
  () => current.value?.phase.startsWith("NIGHT") ?? false,
);
const finished = computed(() =>
  ["GAME_OVER", "GAME_STOPPED"].includes(current.value?.type ?? ""),
);
const secretsVisible = computed(
  () => !live.value && (reveal.value || finished.value),
);
const winnerText = computed(() =>
  game.value?.summary.result === "WEREWOLF_WIN"
    ? "狼人阵营获胜"
    : game.value?.summary.result === "CANCELLED"
      ? "对局已终止 · 无胜负"
      : "好人阵营获胜",
);

// 回放时由事件重建当时的存活状态；进行中的对局始终停在最新事件。
const dead = computed(() => {
  const ids = new Set<string>();
  for (const event of events.value.slice(0, cursor.value + 1)) {
    if (
      (event.type === "PLAYER_EXILED" || event.type === "PLAYER_DIED") &&
      event.targetId
    )
      ids.add(event.targetId);
  }
  return ids;
});
const actionLabel = computed(() => {
  const phase = game.value?.summary.phase;
  if (phase === "NIGHT_WEREWOLF") return "下一名狼人行动";
  if (phase === "NIGHT_SEER") return "下一名预言家行动";
  if (phase === "NIGHT_WITCH") return "下一名女巫行动";
  if (phase === "DAY_DISCUSSION") return "下一名玩家发言";
  if (phase === "DAY_VOTE") return "下一名玩家投票";
  return "下一名玩家行动";
});

// 身份仅从观战接口取出并显示在用户页面；Agent 决策仍使用独立的 AgentContext。
function observerRole(id: string): Role | null {
  return (
    observer.value?.players.find((player) => player.id === id)?.role ??
    game.value?.players.find((player) => player.id === id)?.role ??
    null
  );
}
function showRole(id: string) {
  return secretsVisible.value || hoveredPlayerId.value === id;
}
function onPlayerFocus(event: FocusEvent, id: string) {
  // 鼠标点击造成的焦点不应让身份在鼠标移出后仍保持显示；键盘焦点仍可查看。
  if (
    event.target instanceof HTMLElement &&
    event.target.matches(":focus-visible")
  )
    hoveredPlayerId.value = id;
}
function displayEvent(event: GameEvent) {
  if (!secretsVisible.value) {
    if (event.type === "ROLE_ASSIGNED") return `${event.actorId} 已收到身份牌`;
    if (event.type === "WOLF_VOTE") return "一名狼人已提交夜间行动";
    if (event.type === "WOLF_TARGET") return "狼人目标已确定";
    if (event.type === "SEER_CHECK") return "预言家已完成查验";
    if (event.type === "WITCH_ACTION") return "女巫已完成夜间行动";
  }
  if (event.type === "GAME_START")
    return `${game.value?.config.playerCount ?? 7} 人对局开始`;
  if (event.type === "GAME_OVER") return winnerText.value;
  if (event.type === "PLAYER_DIED") return `${event.targetId} 昨夜出局`;
  if (event.type === "PLAYER_EXILED") return `${event.targetId} 被放逐`;
  return event.text;
}
function highlight(id: string) {
  if (!current.value) return false;
  if (
    !secretsVisible.value &&
    ["WOLF_VOTE", "WOLF_TARGET", "SEER_CHECK", "WITCH_ACTION"].includes(
      current.value.type,
    )
  )
    return false;
  return current.value.actorId === id || current.value.targetId === id;
}
function stop() {
  playing.value = false;
  if (timer) clearInterval(timer);
  timer = undefined;
}
function toggle() {
  if (playing.value) {
    stop();
    return;
  }
  if (cursor.value >= events.value.length - 1) cursor.value = 0;
  playing.value = true;
  timer = setInterval(() => {
    if (cursor.value < events.value.length - 1) cursor.value++;
    else stop();
  }, 750);
}
async function advance(
  command: AdvanceCommand,
  allowTransportReplay: () => boolean = () => true,
) {
  if (!game.value || store.busy) return false;
  const id = game.value.summary.gameId;
  const ok = await store.advanceGame(id, command, allowTransportReplay);
  if (ok && route.params.id === id && game.value?.summary.gameId === id) {
    stop();
    cursor.value = (store.current?.events.length ?? 1) - 1;
  }
  return ok;
}
/** 暂停只取消下一步调度；已发出的模型请求仍由后端完成，避免重复执行同一行动。 */
function stopAutoAdvance() {
  autoAdvancing.value = false;
  autoRun++;
  if (autoTimer) clearTimeout(autoTimer);
  autoTimer = undefined;
}
async function autoStep(run: number, id: string) {
  if (
    !autoAdvancing.value ||
    run !== autoRun ||
    route.params.id !== id ||
    game.value?.summary.gameId !== id
  )
    return;
  const command = game.value.nextCommand;
  if (
    !live.value ||
    command === "NONE" ||
    store.busy ||
    game.value.retryBlocked
  ) {
    stopAutoAdvance();
    return;
  }
  // 必须等待整次行动及观战数据刷新完成，不能用固定间隔并发请求多个 Agent。
  const actionId = game.value.nextActionId;
  const ok = await advance(
    command,
    () => run === autoRun && autoAdvancing.value && route.params.id === id,
  );
  if (run !== autoRun || !autoAdvancing.value) return;
  if (!ok || !live.value) {
    if (
      !ok &&
      live.value &&
      actionId &&
      game.value?.nextActionId === actionId &&
      store.advanceFailure?.confirmedUncommitted &&
      store.advanceFailure.code === "TOKEN_LIMIT" &&
      game.value.recovery?.automaticRetryAvailable &&
      !game.value.retryBlocked
    ) {
      autoNotice.value =
        "本次截断动作确认未提交，将以原配置和原上限有限重试一次；这会产生额外一次调用。再次截断即暂停，不自动解除保护。";
      autoTimer = setTimeout(() => {
        void autoStep(run, id);
      }, 1500);
      return;
    }
    stopAutoAdvance();
    autoNotice.value = ok
      ? "对局已结束，自动推进已停止。"
      : store.advanceFailure?.code === "TOKEN_LIMIT"
        ? "输出预算连续截断，自动推进已暂停；解除保护不会增加本局预算。请先核对推理参数，避免反复点击。"
        : "推进结果未能安全确认或当前请求失败，自动推进已暂停，请先查看状态与诊断。";
    return;
  }
  autoTimer = setTimeout(() => {
    void autoStep(run, id);
  }, 1000);
}
function toggleAutoAdvance() {
  if (autoAdvancing.value) {
    stopAutoAdvance();
    autoNotice.value = store.busy
      ? "已暂停自动推进；当前已发出的行动会完成，随后不再继续。"
      : "已暂停自动推进，可继续手动操作。";
    return;
  }
  if (
    !live.value ||
    store.busy ||
    !game.value ||
    game.value.nextCommand === "NONE" ||
    game.value.retryBlocked
  )
    return;
  autoNotice.value = "";
  autoAdvancing.value = true;
  const run = ++autoRun;
  void autoStep(run, game.value.summary.gameId);
}
async function allowRetry() {
  if (!game.value || store.busy) return;
  stopAutoAdvance();
  if (await store.allowGameRetry(game.value.summary.gameId))
    autoNotice.value =
      "已解除重试保护；仅重置失败计数，不修改当前行动、模型或预算。相同预算反复截断时不会自动循环重试。";
}
async function endGame() {
  if (!game.value || store.stoppingGameId) return;
  if (
    !window.confirm("确定结束这场对局？结束后无法继续，已有过程会保存供回放。")
  )
    return;
  const id = game.value.summary.gameId;
  stopAutoAdvance();
  stop();
  if (await store.stopGame(id)) {
    if (route.params.id === id && game.value?.summary.gameId === id) {
      resetCursor();
      cursor.value = events.value.length - 1;
      autoNotice.value = "对局已结束，已有过程已保存。";
    }
  }
}
function resetCursor() {
  cursor.value = live.value ? Math.max(0, events.value.length - 1) : 0;
}
// 原对局链接在后端重启后转到持久化回放；仍需本浏览器的存档访问凭据。
async function loadOrReplay(id: string) {
  await store.loadGame(id);
  if (route.params.id !== id || store.current) return;
  try {
    const archives = await experimentApi.archives();
    const saved = archives.find(
      (a) => a.gameId === id && a.source === "SINGLE",
    );
    if (saved && route.params.id === id) {
      store.error = "";
      await router.replace(
        `/experiments/${saved.experimentId}/replay/${saved.gameId}`,
      );
    }
  } catch {
    /* 保留原有的载入错误，存档读取失败不能伪装成成功。 */
  }
}
watch(
  () => route.params.id,
  async (id) => {
    stop();
    stopAutoAdvance();
    autoNotice.value = "";
    reveal.value = false;
    hoveredPlayerId.value = null;
    selectedPlayerId.value = "all";
    if (id) {
      await loadOrReplay(String(id));
      if (route.params.id === id) resetCursor();
    }
  },
);
onMounted(async () => {
  const id = String(route.params.id);
  await loadOrReplay(id);
  if (route.params.id === id) resetCursor();
});
onBeforeUnmount(() => {
  stop();
  stopAutoAdvance();
});
</script>

<template>
  <div v-if="game" class="page game-page">
    <div class="page-heading">
      <div>
        <RouterLink to="/history" class="back-link">← 返回对局列表</RouterLink>
        <div class="eyebrow">
          {{ live ? "LIVE GAME" : "GAME REPLAY" }} /
          {{ game.summary.gameId.slice(0, 8).toUpperCase() }}
        </div>
        <h1>{{ live ? "对局进行中" : "对局回放" }}</h1>
        <RouterLink
          :to="`/experiments?id=${game.summary.gameId}`"
          class="small-link"
          >查看实验记录与导出 →</RouterLink
        >
        <p>
          {{
            live
              ? "可逐步操作，或开启自动推进后随时暂停。"
              : "沿时间线查看每一步行动与局势变化。"
          }}
        </p>
      </div>
      <div
        v-if="!live && (finished || reveal)"
        class="winner-badge"
        :class="game.summary.result === 'WEREWOLF_WIN' ? 'wolf' : 'good'"
      >
        {{ winnerText }}
      </div>
    </div>
    <section
      v-if="live && (game.retryBlocked || game.recovery?.code || store.error)"
      class="panel decision-recovery"
    >
      <h2>当前行动诊断与恢复</h2>
      <p v-if="game.recovery">
        错误分类 {{ game.recovery.code }} · 连续失败
        {{ game.recovery.consecutiveFailures }} 次 · 本行动累计截断
        {{ game.recovery.tokenLimitFailures }} 次
      </p>
      <p>
        HTTP 200
        只表示服务返回了响应；输出截断时该动作不会提交。仅在确认动作未提交且有行动栅栏时允许一次有限恢复，相同预算再次截断即暂停。
      </p>
      <PlayerModelsPanel
        v-if="pausedDecision"
        :models="{ [pausedDecision.playerId]: pausedDecision.model }"
      />
      <p>
        这里展示本局冻结的配置。AI
        设置页的修改只影响新对局；解除保护只重置失败计数，不改变本局上限或降低推理。本局没有自动调整预算，不要反复解除保护重试同一问题。
      </p>
    </section>
    <div class="replay-banner" :class="isNight ? 'night' : 'day'">
      <div class="moon-symbol">{{ isNight ? "☾" : "☼" }}</div>
      <div>
        <span class="section-index"
          >{{ isNight ? "NIGHT PHASE" : "DAY PHASE" }} · 第
          {{ current?.day ?? 1 }} 天</span
        >
        <h2>
          {{
            phaseName[
              live ? game.summary.phase : (current?.phase ?? "GAME_START")
            ]
          }}
        </h2>
        <p>{{ current ? displayEvent(current) : "" }}</p>
      </div>
      <div class="banner-counter">
        {{ String(cursor + 1).padStart(2, "0") }}
        <span>/ {{ String(events.length).padStart(2, "0") }}</span>
      </div>
    </div>

    <div v-if="live" class="manual-progress">
      <span class="section-index"
        >{{ autoAdvancing ? "AUTO CONTROL" : "MANUAL CONTROL" }} / 第
        {{ game.summary.days }} 天</span
      >
      <strong>{{ phaseName[game.summary.phase] ?? game.summary.phase }}</strong>
      <p v-if="game.nextCommand === 'NEXT_ACTION'">
        {{
          game.nextActorId
            ? `等待 ${game.nextActorId} 行动。`
            : "等待本阶段下一名特殊身份玩家行动。"
        }}{{
          autoAdvancing
            ? "自动模式将依次调用本阶段的 Agent。"
            : "点击一次只调用这一名 Agent。"
        }}
      </p>
      <p v-else>
        {{
          autoAdvancing
            ? "本阶段行动已完成，将自动进入下一阶段。"
            : "本阶段玩家行动已完成，请确认进入下一阶段。"
        }}
      </p>
      <div class="progress-actions">
        <button
          class="subtle-button danger-button"
          :disabled="!!store.stoppingGameId"
          @click="endGame"
        >
          {{ store.stoppingGameId ? "正在结束…" : "结束对局" }}
        </button>
        <button
          v-if="game.nextCommand === 'NEXT_ACTION'"
          class="primary-button"
          :disabled="store.busy || autoAdvancing || game.retryBlocked"
          @click="advance('NEXT_ACTION')"
        >
          {{ store.busy ? "正在等待 Agent…" : actionLabel }} →
        </button>
        <button
          v-else-if="game.nextCommand === 'COMPLETE_PHASE'"
          class="primary-button"
          :disabled="store.busy || autoAdvancing"
          @click="advance('COMPLETE_PHASE')"
        >
          完成当前阶段 →
        </button>
        <button
          v-else-if="game.nextCommand === 'END_DAY'"
          class="primary-button"
          :disabled="store.busy || autoAdvancing"
          @click="advance('END_DAY')"
        >
          结束白天并进入下一轮 →
        </button>
        <button
          class="subtle-button"
          :aria-pressed="autoAdvancing"
          :disabled="
            !autoAdvancing &&
            (store.busy || game.nextCommand === 'NONE' || game.retryBlocked)
          "
          @click="toggleAutoAdvance"
        >
          {{ autoAdvancing ? "暂停自动推进" : "自动推进" }}
        </button>
        <button
          v-if="game.retryBlocked"
          class="subtle-button"
          :disabled="store.busy"
          @click="allowRetry"
        >
          解除重试保护
        </button>
      </div>
      <p v-if="game.retryBlocked" role="status">
        本次行动连续失败 3
        次，已暂停进一步模型请求。请先查看观战诊断；解除保护不会执行行动，再次推进可能继续产生用量。修改
        AI 设置需新建对局。
      </p>
      <p class="muted" aria-live="polite">
        {{
          autoNotice ||
          (autoAdvancing
            ? "自动推进中：每步完成后等待 1 秒继续，遇到错误或对局结束时停止。"
            : "自动推进会依次完成玩家行动、阶段结算和进入下一轮；离开本页时停止。")
        }}
      </p>
    </div>

    <div class="replay-layout">
      <div class="replay-main">
        <div class="panel player-panel">
          <div class="section-head">
            <div>
              <span class="section-index"
                >PLAYERS /
                {{ String(game.config.playerCount).padStart(2, "0") }}</span
              >
              <h2>参赛玩家</h2>
            </div>
            <button
              v-if="!live"
              class="subtle-button"
              :disabled="finished"
              @click="reveal = !reveal"
            >
              {{ finished ? "身份已揭晓" : reveal ? "隐藏身份" : "揭晓身份" }}
            </button>
          </div>
          <p class="player-hint">
            将鼠标移到身份牌上查看身份；点击玩家筛选下方的私有记录。
          </p>
          <div class="player-grid">
            <button
              v-for="player in game.players"
              :key="player.id"
              type="button"
              class="player-card"
              :class="{
                eliminated: dead.has(player.id),
                focused: highlight(player.id),
                selected: selectedPlayerId === player.id,
              }"
              :aria-label="`查看 ${player.name} 的观战信息`"
              @mouseenter="hoveredPlayerId = player.id"
              @mouseleave="hoveredPlayerId = null"
              @focus="onPlayerFocus($event, player.id)"
              @blur="hoveredPlayerId = null"
              @click="selectedPlayerId = player.id"
            >
              <img
                :src="
                  showRole(player.id) && observerRole(player.id)
                    ? roleImage[observerRole(player.id)!]
                    : '/assets/player.png'
                "
                :alt="
                  showRole(player.id) && observerRole(player.id)
                    ? roleName[observerRole(player.id)!]
                    : '隐藏身份'
                "
              />
              <div class="player-meta">
                <strong>{{ player.name }}</strong
                ><span>{{
                  showRole(player.id) && observerRole(player.id)
                    ? `${roleName[observerRole(player.id)!]}${dead.has(player.id) ? " · 已出局" : ""}`
                    : dead.has(player.id)
                      ? "已出局"
                      : "身份隐藏"
                }}</span>
              </div>
              <span v-if="dead.has(player.id)" class="dead-mark">✕</span>
            </button>
          </div>
        </div>
        <ObserverPanel
          v-model:selected-player-id="selectedPlayerId"
          :notes="observer?.notes ?? null"
          :players="game.players.map((p) => p.id)"
          :cursor="cursor"
          :live="live"
          :knowledge="observer?.knowledge"
          :actions="observer?.actions"
          :models="observer?.models"
          :memory="observer?.memory"
          :event-count="events.length"
        />
        <div v-if="!live" class="panel timeline-panel">
          <div class="section-head">
            <div>
              <span class="section-index">TIMELINE</span>
              <h2>对局时间线</h2>
            </div>
            <span class="muted">共 {{ events.length }} 条事件</span>
          </div>
          <div class="timeline-controls">
            <button
              @click="
                cursor = Math.max(0, cursor - 1);
                stop();
              "
              :disabled="cursor === 0"
            >
              ← 上一步
            </button>
            <button class="play-button" @click="toggle">
              {{ playing ? "Ⅱ 暂停" : "▶ 播放" }}
            </button>
            <button
              @click="
                cursor = Math.min(events.length - 1, cursor + 1);
                stop();
              "
              :disabled="cursor === events.length - 1"
            >
              下一步 →
            </button>
          </div>
          <input
            class="timeline-range"
            type="range"
            min="0"
            :max="Math.max(0, events.length - 1)"
            v-model.number="cursor"
            @input="stop"
          />
          <div class="timeline-endpoints">
            <span>开局</span><span>胜负判定</span>
          </div>
        </div>
      </div>
      <div class="panel event-panel">
        <div class="section-head">
          <div>
            <span class="section-index">EVENT LOG</span>
            <h2>行动记录</h2>
          </div>
        </div>
        <div class="event-list">
          <button
            v-for="(event, offset) in visibleEvents"
            :key="events.length - offset"
            class="event-row"
            :class="{ selected: event === current }"
            :disabled="live"
            @click="
              cursor = events.indexOf(event);
              stop();
            "
          >
            <span class="event-dot"></span
            ><span class="event-text"
              ><small
                >DAY {{ event.day }} ·
                {{ phaseName[event.phase] || event.phase }}</small
              ><strong>{{ displayEvent(event) }}</strong></span
            >
          </button>
        </div>
      </div>
    </div>
    <div class="game-note">
      {{
        live
          ? "公共行动记录继续隐藏真实身份和夜间目标；观战私有信息仅供本地用户查看。"
          : "身份牌在回放结束时自动揭晓，也可将鼠标移至卡片查看。"
      }}
    </div>
  </div>
  <div v-else class="page empty-state">
    {{ store.busy ? "正在载入对局…" : "暂无可展示的对局。" }}
    <RouterLink to="/">返回首页</RouterLink>
  </div>
</template>

<style scoped>
.progress-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 14px;
}
.progress-actions .primary-button {
  margin-top: 0;
}
.progress-actions button[aria-pressed="true"] {
  border-color: #c9a863;
  color: #e2c789;
}
</style>
