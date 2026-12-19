package com.example.werewolf.ai;

import com.example.werewolf.memory.GameMemory;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** 记忆补丁是可选的附加输出；格式有误只丢弃补丁，不为它重试或拒绝合法行动。 */
public final class MemoryOutput {
    private MemoryOutput() { }
    public static GameMemory.Update parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        try {
            if (!node.isObject() || node.size() > 2) return GameMemory.Update.invalidUpdate();
            for (var fields = node.fieldNames(); fields.hasNext();) if (!Set.of("summary", "beliefs").contains(fields.next()))
                return GameMemory.Update.invalidUpdate();
            JsonNode summary = node.path("summary"), beliefs = node.path("beliefs");
            if (!(summary.isMissingNode() || summary.isNull() || summary.isTextual() && summary.textValue().length() <= 240)
                    || !(beliefs.isMissingNode() || beliefs.isNull() || beliefs.isArray() && beliefs.size() <= 6)) return GameMemory.Update.invalidUpdate();
            List<GameMemory.Belief> result = new ArrayList<>();
            if (beliefs.isArray()) for (JsonNode belief : beliefs) {
                if (!belief.isObject() || belief.size() != 5 || !belief.path("targetPlayerId").isTextual()
                        || !belief.path("alignment").isTextual() || !belief.path("confidence").isNumber()
                        || !belief.path("reason").isTextual() || belief.path("reason").textValue().length() > 160
                        || !belief.path("evidenceIds").isArray() || belief.path("evidenceIds").size() > 4) return GameMemory.Update.invalidUpdate();
                List<String> ids = new ArrayList<>();
                for (JsonNode id : belief.path("evidenceIds")) {
                    if (!id.isTextual() || id.textValue().length() > 80) return GameMemory.Update.invalidUpdate();
                    ids.add(id.textValue());
                }
                double confidence = belief.path("confidence").doubleValue();
                if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) return GameMemory.Update.invalidUpdate();
                result.add(new GameMemory.Belief(belief.path("targetPlayerId").textValue(),
                        GameMemory.Alignment.valueOf(belief.path("alignment").textValue()), confidence, ids, belief.path("reason").textValue()));
            }
            return new GameMemory.Update(summary.isTextual() ? summary.textValue() : null, result, false);
        } catch (IllegalArgumentException e) { return GameMemory.Update.invalidUpdate(); }
    }
    public static Map<String, Object> schema() {
        Map<String, Object> belief = Map.of("type", "object", "additionalProperties", false,
                "required", List.of("targetPlayerId", "alignment", "confidence", "evidenceIds", "reason"),
                "properties", Map.of("targetPlayerId", Map.of("type", "string"),
                        "alignment", Map.of("type", "string", "enum", List.of("WEREWOLF", "GOOD", "UNKNOWN")),
                        "confidence", Map.of("type", "number"),
                        "evidenceIds", Map.of("type", "array", "items", Map.of("type", "string")),
                        "reason", Map.of("type", "string")));
        return Map.of("type", List.of("object", "null"), "description", "可选局内记忆更新；summary最多240字，beliefs最多6项，理由最多160字，每项引用1至4个当前memory.facts中的id；UNKNOWN可撤回。无需更新填null。",
                "additionalProperties", false, "required", List.of("summary", "beliefs"),
                "properties", Map.of("summary", Map.of("type", List.of("string", "null")),
                        "beliefs", Map.of("type", "array", "items", belief)));
    }
}
