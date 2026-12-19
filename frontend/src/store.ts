import { defineStore } from "pinia";
import axios from "axios";
import type { KnowledgeMode } from "./knowledge";
import type {
  AdvanceCommand,
  AgentType,
  Game,
  GameConfig,
  GameSummary,
  LlmConfig,
  ObserverView,
} from "./types";

export const useLabStore = defineStore("lab", {
  state: () => ({
    games: [] as GameSummary[],
    current: null as Game | null,
    observer: null as ObserverView | null,
    viewRequest: 0,
    config: {
      playerCount: 7,
      werewolves: 2,
      villagers: 3,
      seers: 1,
      witches: 1,
    } as GameConfig,
    agents: Array<AgentType>(7).fill("RANDOM"),
    // null 表示继承通用设置；这里保存内存运行态，成功连接的浏览器历史由 connectionHistory 单独管理。
    playerModels: Array<LlmConfig | null>(7).fill(null),
    manual: false,
    knowledgeMode: "NONE" as KnowledgeMode,
    memoryMode: "STRUCTURED" as import("./memory").MemoryMode,
    experimentName: "",
    experimentGroup: "",
    experimentNotes: "",
    llm: {
      baseUrl: "",
      apiKey: "",
      model: "",
      temperature: 0.7,
      maxTokens: 1000,
      decisionMode: "JSON",
      requestTimeoutSeconds: 120,
      tokenLimitParameter: "MAX_TOKENS",
      enableThinking: null,
      toolChoiceMode: "REQUIRED",
      thinkingStyle: "ENABLE_THINKING",
      reasoningEffort: null,
      tokenBudgetScope: "UNKNOWN",
    } as LlmConfig,
    busy: false,
    creatingGame: false,
    stoppingGameId: "",
    pendingAdvances: [] as string[],
    error: "",
    advanceFailure: null as {
      code: string;
      confirmedUncommitted: boolean;
      actionId: string | null;
    } | null,
  }),
  actions: {
    /** 结束操作独立于 busy，模型等待时仍可请求中断；旧推进响应不能覆盖结束状态。 */
    async stopGame(id: string): Promise<boolean> {
      if (this.stoppingGameId) return false;
      this.stoppingGameId = id;
      const current = this.current?.summary.gameId === id;
      let request = this.viewRequest;
      if (current) this.busy = true;
      this.error = "";
      try {
        const game = (await axios.post<Game>(`/api/games/${id}/stop`)).data;
        if (
          current &&
          request === this.viewRequest &&
          this.current?.summary.gameId === id
        ) {
          // 结束成功后才废弃旧响应；结束请求失败时原推进仍可正常更新页面。
          request = ++this.viewRequest;
          this.current = game;
          await this.loadObserver(id);
        }
        await this.loadGames();
        return true;
      } catch (error) {
        if (request === this.viewRequest)
          this.error = axios.isAxiosError(error)
            ? error.response?.data?.error || "结束对局失败，请刷新核对状态。"
            : "结束对局失败。";
        return false;
      } finally {
        this.stoppingGameId = "";
        if (current && request === this.viewRequest)
          this.busy = this.pendingAdvances.includes(id);
      }
    },
    /** 改人数时保留已有座位配置，并为新增座位填入 RandomAgent。 */
    setPlayerCount(count: number) {
      this.config.playerCount = count;
      if (!Number.isInteger(count) || count < 3 || count > 20) return;
      this.agents = Array.from(
        { length: count },
        (_, index) => this.agents[index] ?? "RANDOM",
      );
      this.playerModels = Array.from(
        { length: count },
        (_, index) => this.playerModels[index] ?? null,
      );
    },
    setAgent(index: number, type: AgentType) {
      this.agents[index] = type;
      if (type !== "LLM") this.playerModels[index] = null;
    },
    useIndependentModel(index: number, enabled: boolean) {
      if (this.agents[index] !== "LLM") return;
      this.playerModels[index] = enabled ? { ...this.llm } : null;
    },
    async loadGames() {
      try {
        this.games = (await axios.get<GameSummary[]>("/api/games")).data;
        // 后台列表刷新只能清理连接错误，不能抹掉尚未处理的行动或存档错误。
        if (this.error === "无法连接后端，请先启动 Spring Boot 服务。")
          this.error = "";
      } catch {
        this.error = "无法连接后端，请先启动 Spring Boot 服务。";
      }
    },
    async loadGame(id: string) {
      const request = ++this.viewRequest;
      this.busy = true;
      this.current = null;
      this.observer = null;
      try {
        const game = (await axios.get<Game>(`/api/games/${id}`)).data;
        if (request !== this.viewRequest) return;
        this.current = game;
        this.error = "";
        await this.loadObserver(id);
      } catch (error) {
        if (request !== this.viewRequest) return;
        this.error =
          axios.isAxiosError(error) && error.response?.status === 403
            ? "这场对局属于另一浏览器会话，请在创建它的页面打开。"
            : "未找到这场对局，或后端已重启。";
        this.current = null;
      } finally {
        if (request === this.viewRequest) this.busy = false;
      }
    },
    /** 观战数据不参与创建请求，也不拼入 Agent 决策输入。 */
    async loadObserver(id: string) {
      const request = this.viewRequest;
      try {
        const observer = (
          await axios.get<ObserverView>(`/api/games/${id}/observer`)
        ).data;
        if (request === this.viewRequest && this.current?.summary.gameId === id)
          this.observer = observer;
      } catch {
        if (request === this.viewRequest && this.current?.summary.gameId === id)
          this.observer = null;
      }
    },
    async createGame(seed?: number): Promise<string | null> {
      if (this.busy || this.creatingGame) return null;
      const request = ++this.viewRequest;
      this.creatingGame = true;
      // LLM 会话按单步模式创建；自动推进由用户开启，前端仍逐条提交推进指令。
      this.busy = true;
      this.error = "";
      try {
        const body = {
          config: this.config,
          agentTypes: this.agents,
          seed: seed ?? null,
          llm: this.agents.some(
            (type, index) => type === "LLM" && !this.playerModels[index],
          )
            ? this.llm
            : null,
          playerModels: Object.fromEntries(
            this.agents.flatMap((type, index) =>
              type === "LLM" && this.playerModels[index]
                ? [[`player${index + 1}`, this.playerModels[index]]]
                : [],
            ),
          ),
          manual: this.manual || this.agents.includes("LLM"),
          knowledgeMode: this.knowledgeMode,
          memoryMode: this.agents.includes("LLM") ? this.memoryMode : "NONE",
          experimentName: this.experimentName,
          experimentGroup: this.experimentGroup,
          experimentNotes: this.experimentNotes,
        };
        const game = (await axios.post<Game>("/api/games", body)).data;
        // 离开创建页或加载另一对局后，只刷新列表，不用迟到响应覆盖当前页面。
        if (request !== this.viewRequest) {
          await this.loadGames();
          return null;
        }
        this.current = game;
        await this.loadObserver(game.summary.gameId);
        await this.loadGames();
        return request === this.viewRequest ? game.summary.gameId : null;
      } catch (error) {
        if (request !== this.viewRequest) return null;
        this.error = axios.isAxiosError(error)
          ? error.response?.data?.error || "创建对局失败，请检查后端状态。"
          : "创建对局失败。";
        return null;
      } finally {
        this.creatingGame = false;
        if (request === this.viewRequest) this.busy = false;
      }
    },
    async advanceGame(
      id: string,
      command: AdvanceCommand,
      allowTransportReplay: () => boolean = () => true,
    ): Promise<boolean> {
      if (
        this.busy ||
        this.stoppingGameId === id ||
        this.pendingAdvances.includes(id) ||
        this.current?.summary.gameId !== id ||
        this.current.retryBlocked
      )
        return false;
      const request = this.viewRequest;
      const actionId = this.current.nextActionId;
      const revision = this.current.actionRevision;
      const fenced = !!actionId && Number.isSafeInteger(revision);
      // 传输结果不确定时复用整个请求；禁止为重发生成新请求号。
      const payload = fenced
        ? {
            command,
            requestId: crypto.randomUUID(),
            expectedActionId: actionId,
            expectedRevision: revision,
          }
        : { command };
      let transportReplays = 0;
      this.busy = true;
      this.pendingAdvances.push(id);
      this.error = "";
      this.advanceFailure = null;
      const active = () =>
        request === this.viewRequest && this.current?.summary.gameId === id;
      try {
        while (true) {
          try {
            const game = (
              await axios.post<Game>(`/api/games/${id}/advance`, payload)
            ).data;
            if (!active()) return false;
            this.current = game;
            this.error = "";
            this.advanceFailure = null;
            await this.loadObserver(id);
            if (!active()) return false;
            if (game.summary.result !== "ONGOING") await this.loadGames();
            return true;
          } catch (error) {
            if (!active()) return false;
            const response = axios.isAxiosError(error)
              ? error.response
              : undefined;
            const storageFailed =
              response?.data?.code === "STORAGE_ERROR" ||
              (response?.status === 503 &&
                String(response.data?.error ?? "").includes(
                  "实验记录未能保存",
                ));
            this.error =
              response?.data?.error || "推进请求未确认，请先核对当前对局状态。";
            this.advanceFailure = {
              code: storageFailed
                ? "STORAGE_ERROR"
                : response?.data?.code || "UNCONFIRMED",
              confirmedUncommitted: false,
              actionId: actionId ?? null,
            };
            let after: Game | null = null;
            try {
              after = (await axios.get<Game>(`/api/games/${id}`)).data;
              if (!active()) return false;
              this.current = after;
            } catch {
              /* 无法读取状态时不追加模型请求，不能把未知结果当成未执行。 */
            }
            if (!active()) return false;
            const progressed =
              after &&
              (after.summary.result !== "ONGOING" ||
                (fenced &&
                  (after.actionRevision ?? -1) > (revision ?? -1) &&
                  after.nextActionId !== actionId));
            if (progressed) {
              await this.loadObserver(id);
              if (!active()) return false;
              if (storageFailed) {
                this.error =
                  "动作已提交，但存档失败；自动推进已暂停，请检查存储。不要重复执行此动作。";
                return false;
              }
              // 成功响应丢失时，以服务端行动版本确认提交，直接接续新状态，不能重做原动作。
              this.error = "";
              this.advanceFailure = null;
              if (after?.summary.result !== "ONGOING") await this.loadGames();
              return true;
            }
            const sameAction = fenced && after?.nextActionId === actionId;
            if (
              sameAction &&
              (after?.actionRevision ?? -1) > (revision ?? -1)
            ) {
              this.advanceFailure = {
                code:
                  response?.status === 409
                    ? "STALE_ACTION"
                    : response?.status === 400
                      ? "INVALID_COMMAND"
                      : (after?.recovery?.code ?? "ACTION_FAILED"),
                confirmedUncommitted: true,
                actionId: actionId ?? null,
              };
            }
            // 只重放有幂等栅栏、版本未变且已核对未提交的传输请求，最多一次；手动暂停可取消此重放。
            if (
              sameAction &&
              after?.actionRevision === revision &&
              transportReplays === 0 &&
              allowTransportReplay() &&
              !storageFailed &&
              (!response || [408, 502, 503, 504].includes(response.status))
            ) {
              transportReplays++;
              continue;
            }
            await this.loadObserver(id);
            return false;
          }
        }
      } finally {
        this.pendingAdvances = this.pendingAdvances.filter(
          (value) => value !== id,
        );
        if (request === this.viewRequest) this.busy = false;
        else if (
          this.current?.summary.gameId === id &&
          this.current.summary.result !== "ONGOING" &&
          !this.stoppingGameId
        )
          this.busy = false;
      }
    },
    /** 仅解除后端重试保护；之后仍需用户点击行动或重新开启自动推进。 */
    async allowGameRetry(id: string): Promise<boolean> {
      if (this.busy || this.current?.summary.gameId !== id) return false;
      const request = this.viewRequest;
      this.busy = true;
      this.error = "";
      try {
        const game = (await axios.post<Game>(`/api/games/${id}/retry`)).data;
        if (request !== this.viewRequest || this.current?.summary.gameId !== id)
          return false;
        this.current = game;
        return true;
      } catch (error) {
        if (request === this.viewRequest && this.current?.summary.gameId === id)
          this.error = axios.isAxiosError(error)
            ? error.response?.data?.error || "解除保护失败。"
            : "解除保护失败。";
        return false;
      } finally {
        if (request === this.viewRequest) this.busy = false;
      }
    },
  },
});
