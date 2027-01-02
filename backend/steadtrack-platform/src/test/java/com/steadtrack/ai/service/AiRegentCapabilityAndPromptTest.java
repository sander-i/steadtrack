// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.domain.AiModels.AgentCapability;
import com.steadtrack.ai.domain.AiModels.Stage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** T-10 capabilities 白名单解析与 T-15 prompt 渲染单测（REGENT 协议）。 */
class AiRegentCapabilityAndPromptTest {

    @Test
    void sanitizeTopLevelKeepsOnlyWhitelistAndDropsSensitiveFields() {
        java.util.Map<String, Object> raw = new java.util.LinkedHashMap<>();
        raw.put("agentId", " coding-agent ");
        raw.put("model", "deepseek-v4");
        raw.put("contextWindow", 128000);
        raw.put("thinkingLevels", List.of("off", "low", "bogus"));
        raw.put("defaultThinkingLevel", "low");
        raw.put("class", "MAIN");
        raw.put("adapter", "cli");
        raw.put("transport", "stdio");
        raw.put("stages", List.of("coding", "TESTING", "UNKNOWN"));
        raw.put("maxConcurrency", 2);
        raw.put("version", "1.2.3");
        raw.put("platform", "windows-amd64");
        raw.put("hostname", " ws-dev-01 ");
        raw.put("bin", "C:/secret/regent.exe");
        raw.put("args", List.of("--token", "abc"));
        raw.put("env", Map.of("API_KEY", "sk-xxx"));
        raw.put("workspacePath", "D:/private");
        raw.put("agents", List.of(
                Map.of("agentId", "a1", "model", "m1", "bin", "C:/x.exe", "maxConcurrency", 1),
                Map.of("model", "missing-agent-id"),
                Map.of("agentId", "a2", "thinkingLevels", List.of("high"),
                        "defaultThinkingLevel", "off", "contextWindow", -1)));

        Map<String, Object> safe = AiExecutorCapabilityParser.sanitizeTopLevel(raw);

        assertThat(safe).containsEntry("agentId", "coding-agent")
                .containsEntry("model", "deepseek-v4")
                .containsEntry("contextWindow", 128000)
                .containsEntry("defaultThinkingLevel", "low")
                .containsEntry("class", "main")
                .containsEntry("maxConcurrency", 2)
                .containsEntry("platform", "windows-amd64")
                .containsEntry("hostname", "ws-dev-01");
        assertThat(AiExecutorCapabilityParser.WHITELIST).hasSize(13).contains("hostname");
        assertThat(safe).doesNotContainKeys("bin", "args", "env", "workspacePath");
        assertThat(safe.get("thinkingLevels")).isEqualTo(List.of("off", "low"));
        assertThat(safe.get("stages")).isEqualTo(List.of("CODING", "TESTING"));
        String json = safe.toString();
        assertThat(json).doesNotContain("secret", "sk-xxx", "C:/x.exe");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> agents = (List<Map<String, Object>>) safe.get("agents");
        assertThat(agents).hasSize(2);
        assertThat(agents.get(0)).containsEntry("agentId", "a1").doesNotContainKey("bin");
        // defaultThinkingLevel 不在 thinkingLevels 数组内 → 丢弃；非法 contextWindow → 置空不写入
        assertThat(agents.get(1)).containsEntry("agentId", "a2")
                .doesNotContainKeys("defaultThinkingLevel", "contextWindow");
    }

    @Test
    void hostnameIsTrimmedBeforeTruncationAtNodeAndAgentLevels() {
        String nodeHost = "n".repeat(255);
        String agentHost = "a".repeat(255);
        Map<String, Object> safe = AiExecutorCapabilityParser.sanitizeTopLevel(Map.of(
                "hostname", "  " + nodeHost + "-extra  ",
                "unknown", "ignored",
                "agents", List.of(
                        Map.of("agentId", "a1", "hostname", "  ws-dev-01  ", "unknown", "ignored"),
                        Map.of("agentId", "a2", "hostname", "  " + agentHost + "-extra  "))));

        assertThat(safe).containsOnlyKeys("hostname", "agents").containsEntry("hostname", nodeHost);
        assertThat(safe.get("agents")).isEqualTo(List.of(
                Map.of("agentId", "a1", "hostname", "ws-dev-01"),
                Map.of("agentId", "a2", "hostname", agentHost)));
    }

    @Test
    void blankOrMissingHostnamesAreOmitted() {
        Map<String, Object> safe = AiExecutorCapabilityParser.sanitizeTopLevel(Map.of(
                "hostname", " \t ",
                "agents", List.of(Map.of("agentId", "a1", "hostname", "  "), Map.of("agentId", "a2"))));

        assertThat(safe).doesNotContainKey("hostname");
        assertThat(safe.get("agents")).isEqualTo(List.of(Map.of("agentId", "a1"), Map.of("agentId", "a2")));
    }

    @Test
    void parseAgentsSupportsAggregateAndPerAgentAndFallbackFromNodeName() {
        Map<String, Object> aggregateCaps = AiExecutorCapabilityParser.sanitizeTopLevel(Map.of(
                "agents", List.of(
                        Map.of("agentId", "a1", "model", "m1"),
                        Map.of("agentId", "a2", "model", "m2", "thinkingLevels",
                                List.of("high"), "defaultThinkingLevel", "high"))));
        List<AgentCapability> agents = AiExecutorCapabilityParser.parseAgents(aggregateCaps);
        assertThat(agents).extracting(AgentCapability::agentId).containsExactly("a1", "a2");
        assertThat(agents.get(1).defaultThinkingLevel()).isEqualTo("high");

        Map<String, Object> perAgentCaps = AiExecutorCapabilityParser.sanitizeTopLevel(Map.of(
                "agentId", "solo", "model", "m"));
        assertThat(AiExecutorCapabilityParser.parseAgents(perAgentCaps))
                .extracting(AgentCapability::agentId).containsExactly("solo");

        assertThat(AiExecutorCapabilityParser.fallbackAgentIdFromNodeName(
                "st-win-01-coding-agent")).isEqualTo("agent");
        assertThat(AiExecutorCapabilityParser.fallbackAgentIdFromNodeName("nohyphen")).isNull();
    }

    @Test
    void promptFirstRoundUsesRelativeDocPathsAndListsRequiredKeys() {
        AiJobPromptRenderer renderer = new AiJobPromptRenderer(new com.steadtrack.ai.config.AiProperties());
        String prompt = renderer.render(new AiJobPromptRenderer.PromptInput(
                Stage.CODING, "ST", "ST-1", "新增登录页", "请按 docs\\guide.md 的约定实现，参考 API_KEY 不要泄露",
                "agent/ST-1", "main", List.of(), "D:/work/repo", null, null, null, List.of(), false));

        assertThat(prompt).contains("docs\\guide.md")
                .doesNotContain("D:/work/repo")
                .doesNotContain("D:\\work\\repo")
                .contains("status")
                .contains("summary")
                .contains("artifacts")
                .contains("checks")
                .contains("remaining")
                .contains("handoff_hint")
                .contains("artifacts.changed")
                .contains("changedFiles")
                .contains("commitSha")
                .contains("分支")
                .contains("不要创建 MR");
        assertThat(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(65536);
    }

    @Test
    void promptNextRoundAppendsAbsolutePathForMissingDocsOnly() {
        Map<String, Object> prevResult = Map.of(
                "summary", "需求已理解，但未找到文档：docs\\guide.md，已查过根目录",
                "remaining", List.of("未找到文档：docs\\architecture.md"));
        List<String> missing = AiJobPromptRenderer.detectMissingDocs(prevResult);
        assertThat(missing).containsExactlyInAnyOrder("docs\\guide.md", "docs\\architecture.md");

        AiJobPromptRenderer renderer = new AiJobPromptRenderer(new com.steadtrack.ai.config.AiProperties());
        String prompt = renderer.render(new AiJobPromptRenderer.PromptInput(
                Stage.TESTING, "ST", "ST-1", "新增登录页",
                "请按 docs\\guide.md 与 docs\\architecture.md 实现；docs\\other.md 也要看",
                "agent/ST-1", "main", List.of(), "D:\\work\\repo", null, null, null, missing, false));

        assertThat(prompt).contains("D:\\work\\repo\\docs\\guide.md");
        assertThat(prompt).contains("D:\\work\\repo\\docs\\architecture.md");
        assertThat(prompt).doesNotContain("D:\\work\\repo\\docs\\other.md");
        assertThat(prompt).contains("checks.passed");
        assertThat(prompt).contains("results");
    }

    @Test
    void acceptancePromptRequiresAcceptedAndCommitSha() {
        AiJobPromptRenderer renderer = new AiJobPromptRenderer(new com.steadtrack.ai.config.AiProperties());
        String prompt = renderer.render(new AiJobPromptRenderer.PromptInput(
                Stage.ACCEPTANCE, "ST", "ST-2", "验收", "说明", "agent/ST-2", "main",
                List.of("登录成功跳转首页", "错误密码有提示"), "D:/repo", "上一轮摘要", null,
                null, List.of(), true));
        assertThat(prompt).contains("checks.accepted").contains("artifacts.commitSha")
                .contains("登录成功跳转首页").contains("只读");
    }
}
