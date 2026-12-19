# 局内结构化 Memory

## 新增内容与使用方法

1. 在总览将玩家设为 LLM Agent，在“局内 Memory”选择“结构化记忆”或“关闭”。新页面默认开启，关闭模式保留原有基础上下文，便于进行对照实验。
2. 创建后该场模式固定；每名 LLM 玩家在行动前获得自己独立的记忆，身份随机分配、不同座位模型不会破坏隔离。
3. 在对局“观战私有信息”展开“局内结构化 Memory”，通过原有玩家筛选查看指定玩家。
4. 在回放中拖动时间线查看当时的记忆；实验详情也可查看完整存档的最新状态。导出完整 JSON 后，可在另一电脑导入并查看同样的记忆快照。
5. 实验记录和对照分析可按 Memory 模式筛选，比较关闭与开启后的表现。旧 LLM 记录缺少该字段时标为未知，不会冒充关闭基线。

## 记忆结构与设计原因

### 程序维护的来源事实

- 当前存活、出局名单和本人药剂余量。
- 裁判公开公告、死亡、放逐与已提交投票。
- 本人成功行动：行动类型、目标和轮次，狼人个人袭击意向与最终狼刀回执分别保留。
- 本人私有查验及狼人队友。预言家查验仅表示好人／狼人，不推断具体好人身份。
- 玩家公开发言单独标为 `CLAIM`，代表“某玩家说过这句话”，不代表发言内容为真。

每条证据有固定 ID、来源、轮次、类型、行动者、目标和文字摘要。来源为 `PUBLIC`、`PRIVATE`、`OWN_ACTION` 或 `CLAIM`。来源事实由玩家原有白名单上下文生成，模型不能新增、删除或改写事实。

### 模型维护的判断

- `summary`：最多 240 字的个人局势摘要，明确标为推测。
- `beliefs`：按目标玩家保存阵营倾向、0–1 主观置信度、证据 ID 和最多 160 字的依据摘要。
- 一次最多更新 6 名玩家，每项最多引用 4 个当前可见证据。更新替换对应目标的旧判断，未提及的判断保留；`UNKNOWN` 撤回旧判断。
- 置信度不是统计校准后的概率，也不是裁判提供的真实身份。

程序拒绝不存在的玩家、本人作为判断目标、无依据判断、无效证据 ID、越界置信度以及与本人已知查验或狼队友矛盾的更新。新的真实查验也会清理相冲突的旧判断。自然语言摘要及推理是否合理仍需实验分析，结构校验不能保证模型理解正确。

## 更新与失败处理

JSON 模式在原动作对象中附带可选的 `memoryUpdate`；工具模式在同一个行动工具参数中携带。严格工具 schema 将此字段声明为必填但可为 `null`，普通工具可省略。不开启 Memory 时不增加工具字段或记忆更新提示。

```json
{
  "action": "VOTE",
  "targetPlayerId": "player3",
  "reasoning": "依据公开投票选择目标",
  "memoryUpdate": {
    "summary": "当前仍需核对玩家说法和投票行为。",
    "beliefs": [
      {
        "targetPlayerId": "player3",
        "alignment": "WEREWOLF",
        "confidence": 0.6,
        "evidenceIds": ["public:0"],
        "reason": "参考已观察到的证据，后续仍需验证。"
      }
    ]
  }
}
```

示例 ID 必须替换成实际请求中 `memory.facts` 提供的 ID。模型可以不更新 Memory，此时程序事实仍会刷新。

Memory 不增加模型调用，不进行额外的总结请求。附加补丁结构无效时忽略整个补丁并记录 `IGNORED_INVALID`，合法行动照常执行；原有动作 JSON、参数总长度、工具数量及规则校验继续生效。行动失败或取消时只保留当时的 `INPUT` 快照，不接纳该次模型判断。合法行动完整执行后保存 `COMMITTED` 快照及更新状态，查验、药剂消耗和本人行动同时反映在新事实中。

## 存储、回放与上限

- 完整 JSON 使用 `games[].memory` 保存模式、快照和已裁剪数量；保持 `schemaVersion = 1` 的增量字段兼容。旧记录没有 Memory 时显示未记录，不从完整身份表或观战摘要补造。
- 快照记录玩家、轮次、阶段、事件位置、行动序号和输入／提交状态。回放仅选取不晚于当前游标的快照，最终事件处也能看到最后一次提交。
- 每份快照最多 80 条来源记录，单条文字最多 200 字；优先保留私有线索与已有判断证据，并为公开事件、发言和本人行动分别保留位置。当前完整生死名单及药剂字段不受文字裁剪影响。
- 每局最多 600 份历史快照，并按 JSON 最坏转义长度保守估算，限制 Memory 记录在 8 MiB 以内。优先移除较早且非各玩家最后状态的快照，保留出局玩家的最后状态；页面提示裁剪数量。
- 实验 JSON、导入校验、本地持久化和重启读取保留 Memory。对局 CSV 追加模式、快照数及裁剪数；行动 CSV 追加模式、更新状态、模型摘要与判断。被裁剪或失败行动没有提交后快照时留空。
- Memory 在同一局内持续使用，不写入共享角色知识库，不跨局学习，也不恢复重启前的进行中游戏。

Memory 增加模型输入和可选输出的长度，可能增加 Token 用量；输出额度仍由用户设置，程序不会暗中修改模型参数。建议固定身份、座位模型、知识库版本等条件，分别运行 Memory 关闭和开启的实验。

## 信息隔离

Memory 构建器只接收该玩家的 `AgentContext`，不读取全量 `GameState`、其他玩家记忆、身份表或观战面板。公共接口不返回 Memory，私有观战和存档继续使用原有访问凭据。页面只用普通文本渲染，推进请求不接受浏览器传入的记忆；导入仅恢复回放数据，不执行其中内容或创建 Agent。

## 代码位置

- `backend/src/main/java/com/example/werewolf/memory/GameMemory.java`：类型、个人记忆、证据选择、更新校验和有界历史。
- `backend/src/main/java/com/example/werewolf/game/GameEngine.java`、`GameState.java`：输入快照、成功提交后更新与生命周期。
- `backend/src/main/java/com/example/werewolf/agent/AgentContext.java`、`AgentResponse.java`、`LlmAgent.java`：个人上下文与提示词、同次行动返回补丁。
- `backend/src/main/java/com/example/werewolf/ai/MemoryOutput.java`、`GameActionTools.java`：宽容解析附加记忆、工具 schema 与动作校验分离。
- `backend/src/main/java/com/example/werewolf/service/GameService.java`：开局模式冻结和私有观战接口。
- `backend/src/main/java/com/example/werewolf/experiment/ExperimentRecord.java`、`ExperimentImport.java`、`ExperimentAnalysis.java`、`ExperimentCsv.java`：持久化契约、导入校验、筛选对照和导出。
- `frontend/src/memory.ts`、`components/MemoryPanel.vue`：页面类型与观战／回放共用面板。
- `frontend/src/store.ts`、`views/HomeView.vue`、`components/AnalysisFilters.vue`：开局开关及实验筛选。
- `backend/src/test/java/com/example/werewolf/memory/`：领域与完整行动流程测试。

## 验证

后端在 backend 执行 `.\mvnw.cmd test`；前端在 frontend 执行 `npm run build`。

新增 13 项后端测试：事实与说法区分、证据和置信度校验、已知事实优先、判断撤回、跨轮持续、多人信息隔离、药剂与本人行动刷新、快照数量和大小上限、无额外调用、非法动作和取消不写入、工具／严格工具兼容、导出导入与重启、旧记录和筛选兼容。合计 130 项测试通过。

独立浏览器验收使用本机模拟模型及临时数据目录，验证不同座位与不同输出模式、私有记忆输入、观战玩家筛选、回放前后拖动不泄露未来判断、跨电脑导入及手机页面。共 11 次行动对应 11 次模型调用，无页面脚本错误；未调用真实收费模型，未删除用户存档。

本次引擎版本为 `0.6.0-structured-memory`。

已启动新版后端（8080），前端（5173）可访问。启动前后核对文件哈希，13 份现有实验存档和知识库文件保持原样，接口恢复 13 份记录及 14 条知识。既有记录不会被追补或改写为带 Memory 的对局。
