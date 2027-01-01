// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.AgentCapability;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * REGENT 节点心跳 capabilities 白名单解析器（T-10 / F2）。
 *
 * <p>仅保留 13 个顶层字段：{@code agentId / model / contextWindow / thinkingLevels /
 * defaultThinkingLevel / class / adapter / transport / stages / maxConcurrency / version /
 * platform / hostname}，以及 {@code agents[]} 每项（同样含 {@code agentId}）。未知键（尤其是
 * {@code bin/args/env/路径}）一律丢弃，不落库、不回传。</p>
 */
public final class AiExecutorCapabilityParser {

    public static final Set<String> WHITELIST = Set.of(
            "agentId", "model", "contextWindow", "thinkingLevels", "defaultThinkingLevel",
            "class", "adapter", "transport", "stages", "maxConcurrency", "version", "platform",
            "hostname");

    public static final Set<String> THINKING_LEVELS = Set.of("off", "low", "medium", "high");

    public static final Set<String> AGENT_CLASSES =
            Set.of("main", "assistant", "subagent", "subtask");

    public AiExecutorCapabilityParser() {
    }

    /** 校验 class 是否合法（供节点配置与 capabilities 共用）。 */
    public static String normalizeAgentClass(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return AGENT_CLASSES.contains(value) ? value : null;
    }

    /** 合法 thinkingLevel 归一化；非法返回 null。 */
    public static String normalizeThinkingLevel(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return THINKING_LEVELS.contains(value) ? value : null;
    }

    /**
     * 过滤顶层 capabilities 为白名单字段；空值字段不写入。
     */
    public static Map<String, Object> sanitizeTopLevel(Map<String, Object> raw) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return safe;
        }
        String agentId = trimmed(raw.get("agentId"), 64);
        if (agentId != null) {
            safe.put("agentId", agentId);
        }
        putString(safe, "model", raw.get("model"), 128);
        Integer contextWindow = positiveInt(raw.get("contextWindow"));
        if (contextWindow != null) {
            safe.put("contextWindow", contextWindow);
        }
        List<String> levels = parseThinkingLevels(raw.get("thinkingLevels"));
        if (levels != null) {
            safe.put("thinkingLevels", levels);
        }
        String defaultLevel = normalizeThinkingLevel(trimmed(raw.get("defaultThinkingLevel"), 16));
        if (defaultLevel != null && (levels == null || levels.contains(defaultLevel))) {
            safe.put("defaultThinkingLevel", defaultLevel);
        }
        String agentClass = normalizeAgentClass(trimmed(raw.get("class"), 16));
        if (agentClass != null) {
            safe.put("class", agentClass);
        }
        putString(safe, "adapter", raw.get("adapter"), 64);
        putString(safe, "transport", raw.get("transport"), 64);
        List<String> stages = parseStages(raw.get("stages"));
        if (stages != null) {
            safe.put("stages", stages);
        }
        Integer maxConcurrency = positiveInt(raw.get("maxConcurrency"));
        if (maxConcurrency != null) {
            safe.put("maxConcurrency", maxConcurrency);
        }
        putString(safe, "version", raw.get("version"), 64);
        putString(safe, "platform", raw.get("platform"), 64);
        putString(safe, "hostname", raw.get("hostname"), 255);
        Object agentsRaw = raw.get("agents");
        if (agentsRaw instanceof List<?> list) {
            List<Map<String, Object>> agents = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> converted = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() != null) {
                            converted.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                    Map<String, Object> sanitized = sanitizeAgentEntry(converted);
                    if (!sanitized.isEmpty()) {
                        agents.add(sanitized);
                    }
                }
            }
            if (!agents.isEmpty()) {
                safe.put("agents", agents);
            }
        }
        return safe;
    }

    /** 单个 agent 条目（agents[] 元素）白名单过滤。 */
    public static Map<String, Object> sanitizeAgentEntry(Map<String, Object> raw) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (raw == null) {
            return safe;
        }
        String agentId = trimmed(raw.get("agentId"), 64);
        if (agentId == null) {
            return safe;
        }
        safe.put("agentId", agentId);
        putString(safe, "model", raw.get("model"), 128);
        Integer contextWindow = positiveInt(raw.get("contextWindow"));
        if (contextWindow != null) {
            safe.put("contextWindow", contextWindow);
        }
        List<String> levels = parseThinkingLevels(raw.get("thinkingLevels"));
        if (levels != null) {
            safe.put("thinkingLevels", levels);
        }
        String defaultLevel = normalizeThinkingLevel(trimmed(raw.get("defaultThinkingLevel"), 16));
        if (defaultLevel != null && (levels == null || levels.contains(defaultLevel))) {
            safe.put("defaultThinkingLevel", defaultLevel);
        }
        String agentClass = normalizeAgentClass(trimmed(raw.get("class"), 16));
        if (agentClass != null) {
            safe.put("class", agentClass);
        }
        putString(safe, "adapter", raw.get("adapter"), 64);
        putString(safe, "transport", raw.get("transport"), 64);
        List<String> stages = parseStages(raw.get("stages"));
        if (stages != null) {
            safe.put("stages", stages);
        }
        Integer maxConcurrency = positiveInt(raw.get("maxConcurrency"));
        if (maxConcurrency != null) {
            safe.put("maxConcurrency", maxConcurrency);
        }
        putString(safe, "version", raw.get("version"), 64);
        putString(safe, "platform", raw.get("platform"), 64);
        putString(safe, "hostname", raw.get("hostname"), 255);
        return safe;
    }

    /**
     * 从已过滤的顶层 capabilities 解析 agent 列表：
     * {@code agents[]} 非空时按 aggregate 解析；否则若顶层含 agentId 按 per-agent 解析。
     */
    @SuppressWarnings("unchecked")
    public static List<AgentCapability> parseAgents(Map<String, Object> sanitized) {
        List<AgentCapability> result = new ArrayList<>();
        if (sanitized == null || sanitized.isEmpty()) {
            return result;
        }
        Object agentsRaw = sanitized.get("agents");
        if (agentsRaw instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    AgentCapability capability = toCapability((Map<String, Object>) map, null);
                    if (capability != null) {
                        result.add(capability);
                    }
                }
            }
            return result;
        }
        String topAgentId = trimmed(sanitized.get("agentId"), 64);
        if (topAgentId != null) {
            AgentCapability capability = toCapability(sanitized, topAgentId);
            if (capability != null) {
                result.add(capability);
            }
        }
        return result;
    }

    private static AgentCapability toCapability(Map<String, Object> map, String forcedAgentId) {
        String agentId = forcedAgentId != null ? forcedAgentId : trimmed(map.get("agentId"), 64);
        if (agentId == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        List<String> levels = map.get("thinkingLevels") instanceof List<?> l
                ? (List<String>) l : null;
        @SuppressWarnings("unchecked")
        List<String> stages = map.get("stages") instanceof List<?> l ? (List<String>) l : null;
        return new AgentCapability(
                agentId,
                trimmed(map.get("model"), 128),
                positiveInt(map.get("contextWindow")),
                levels == null ? null : List.copyOf(levels),
                normalizeThinkingLevel(trimmed(map.get("defaultThinkingLevel"), 16)),
                normalizeAgentClass(trimmed(map.get("class"), 16)),
                trimmed(map.get("adapter"), 64),
                trimmed(map.get("transport"), 64),
                stages == null ? null : List.copyOf(stages),
                positiveInt(map.get("maxConcurrency")),
                trimmed(map.get("version"), 64),
                new LinkedHashMap<>(map));
    }

    /** 按 agent 聚合的 maxConcurrency（只统计上报了正整数值的条目）。 */
    public static Integer minReportedConcurrency(List<AgentCapability> agents) {
        Integer min = null;
        if (agents == null) {
            return null;
        }
        for (AgentCapability agent : agents) {
            Integer value = agent.maxConcurrency();
            if (value != null && value > 0) {
                min = min == null ? value : Math.min(min, value);
            }
        }
        return min;
    }

    /** 合法 class：顶层 capabilities.class。 */
    public static String capabilityClass(Map<String, Object> capabilities) {
        if (capabilities == null) {
            return null;
        }
        return normalizeAgentClass(trimmed(capabilities.get("class"), 16));
    }

    /** per-agent 节点缺省 agentId 回退：节点名按 '-' 分段取最后一段。 */
    public static String fallbackAgentIdFromNodeName(String nodeName) {
        if (nodeName == null) {
            return null;
        }
        String trimmed = nodeName.trim();
        int idx = trimmed.lastIndexOf('-');
        if (idx <= 0 || idx == trimmed.length() - 1) {
            return null;
        }
        String candidate = trimmed.substring(idx + 1).trim();
        return candidate.isEmpty() ? null : candidate;
    }

    private static void putString(Map<String, Object> target, String key, Object value,
            int maxLen) {
        String text = trimmed(value, maxLen);
        if (text != null) {
            target.put(key, text);
        }
    }

    private static String trimmed(Object value, int maxLen) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    private static Integer positiveInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d <= 0 || d != Math.floor(d)) {
                return null;
            }
            return n.intValue() > 0 ? n.intValue() : null;
        }
        if (value instanceof String str) {
            try {
                int parsed = Integer.parseInt(str.trim());
                return parsed > 0 ? parsed : null;
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    private static List<String> parseThinkingLevels(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        Set<String> valid = new LinkedHashSet<>();
        for (Object item : list) {
            String level = normalizeThinkingLevel(item == null ? null : String.valueOf(item));
            if (level != null) {
                valid.add(level);
            }
        }
        return valid.isEmpty() ? null : new ArrayList<>(valid);
    }

    private static List<String> parseStages(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        Set<String> valid = new LinkedHashSet<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String stage = String.valueOf(item).trim().toUpperCase(Locale.ROOT);
            if (Set.of("CODING", "TESTING", "ACCEPTANCE", "RELEASE").contains(stage)) {
                valid.add(stage);
            }
        }
        return valid.isEmpty() ? null : new ArrayList<>(valid);
    }
}
