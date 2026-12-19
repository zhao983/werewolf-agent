package com.example.werewolf.ai;

/** 字段名称和计量口径独立；兼容服务的 max_tokens 也可能包含推理。 */
public enum TokenBudgetScope { UNKNOWN, TOTAL_OUTPUT, ANSWER_ONLY }
