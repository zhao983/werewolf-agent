/** 局内 Memory 仅通过观战/存档接口展示，页面不会将它作为推进参数提交。 */
export type MemoryMode = "NONE" | "STRUCTURED";
export interface MemoryFact {
  id: string;
  day: number;
  source: "PUBLIC" | "PRIVATE" | "OWN_ACTION" | "CLAIM";
  kind: string;
  actorId: string | null;
  targetPlayerId: string | null;
  alignment: "WEREWOLF" | "GOOD" | "UNKNOWN" | null;
  text: string;
}
export interface MemoryBelief {
  targetPlayerId: string;
  alignment: "WEREWOLF" | "GOOD" | "UNKNOWN";
  confidence: number;
  evidenceIds: string[];
  reason: string;
}
export interface MemorySnapshot {
  playerId: string;
  day: number;
  phase: string;
  eventIndex: number;
  actionSequence: number;
  stage: "INPUT" | "COMMITTED";
  alivePlayerIds: string[];
  deadPlayerIds: string[];
  antidoteAvailable: boolean | null;
  poisonAvailable: boolean | null;
  facts: MemoryFact[];
  beliefs: MemoryBelief[];
  summary: string;
  updateStatus: string;
}
export interface MemoryRun {
  mode: MemoryMode;
  snapshots: MemorySnapshot[];
  discardedSnapshots: number;
}
export const memoryModeLabel: Record<string, string> = {
  NONE: "关闭 Memory",
  STRUCTURED: "结构化 Memory",
  UNKNOWN: "旧记录，Memory 未记录",
  NOT_APPLICABLE: "不使用 LLM",
};
