package com.steadtrack.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.ai.config.AiExecutorNodeConfig.NodeEntry;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class AiExecutorNodeConfigTest {

    @Test
    void parsesMultiNodeSeparatedByCommaSemicolonAndNewline() {
        List<NodeEntry> entries = AiExecutorNodeConfig.parse(
                " node-a = token-a ,\n node-b=token-b;\r\n\t; node-c=token-c ");

        assertThat(entries).extracting(NodeEntry::name)
                .containsExactly("node-a", "node-b", "node-c");
        assertThat(entries).extracting(NodeEntry::token)
                .containsExactly("token-a", "token-b", "token-c");
    }

    @Test
    void ignoresBlankAndMalformedEntries() {
        List<NodeEntry> entries = AiExecutorNodeConfig.parse(
                " , ;\n bad-without-separator, =token-only, node-empty=, = , good=token-good ");

        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).name()).isEqualTo("good");
        assertThat(entries.get(0).token()).isEqualTo("token-good");
        assertThat(AiExecutorNodeConfig.parse(null)).isEmpty();
        assertThat(AiExecutorNodeConfig.parse(" \n ; ")).isEmpty();
    }

    @Test
    void laterEntryOverridesSameNodeName() {
        List<NodeEntry> entries = AiExecutorNodeConfig.parse(
                "node-a=token-old, node-b=token-b, node-a=token-new");

        Map<String, String> byName = entries.stream()
                .collect(Collectors.toMap(NodeEntry::name, NodeEntry::token));
        assertThat(byName).containsEntry("node-a", "token-new")
                .containsEntry("node-b", "token-b").hasSize(2);
    }

    @Test
    void laterDuplicateTokenForDifferentNodeIsSkipped() {
        List<NodeEntry> entries = AiExecutorNodeConfig.parse(
                "node-a=shared, node-b=shared, node-c=other");

        assertThat(entries).extracting(NodeEntry::name)
                .containsExactly("node-a", "node-c");
        assertThat(entries.get(0).token()).isEqualTo("shared");
    }

    @Test
    void overridingNodeReleasesPreviousTokenForLaterNodes() {
        List<NodeEntry> entries = AiExecutorNodeConfig.parse(
                "node-a=token-1, node-b=token-2, node-a=token-3, node-c=token-1");

        Map<String, String> byName = entries.stream()
                .collect(Collectors.toMap(NodeEntry::name, NodeEntry::token));
        assertThat(byName).containsEntry("node-a", "token-3")
                .containsEntry("node-b", "token-2")
                .containsEntry("node-c", "token-1");
    }

    @Test
    void legacySingleNodeConfigStillResolvesWhenNodesEmpty() {
        AiProperties.Executor executor = new AiProperties.Executor();
        executor.setToken("legacy-token");
        executor.setNodeName("legacy-node");

        List<NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);

        assertThat(entries).containsExactly(new NodeEntry("legacy-node", "legacy-token"));
    }

    @Test
    void legacyConfigFallsBackToDefaultNodeNameWhenBlank() {
        AiProperties.Executor executor = new AiProperties.Executor();
        executor.setToken("legacy-token");
        executor.setNodeName("  ");

        List<NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);

        assertThat(entries).containsExactly(new NodeEntry("default", "legacy-token"));
    }

    @Test
    void nodesListTakesPrecedenceOverLegacyConfigOnNameConflict() {
        AiProperties.Executor executor = new AiProperties.Executor();
        executor.setNodes("node-a=token-a, node-b=token-b");
        executor.setToken("legacy-token");
        executor.setNodeName("node-a");

        List<NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);

        assertThat(entries).containsExactly(
                new NodeEntry("node-a", "token-a"),
                new NodeEntry("node-b", "token-b"));
    }

    @Test
    void legacyConfigWithDistinctNameIsAppendedToNodesList() {
        AiProperties.Executor executor = new AiProperties.Executor();
        executor.setNodes("node-a=token-a");
        executor.setToken("legacy-token");
        executor.setNodeName("node-legacy");

        List<NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);

        assertThat(entries).containsExactly(
                new NodeEntry("node-a", "token-a"),
                new NodeEntry("node-legacy", "legacy-token"));
    }

    @Test
    void legacyConfigReusingTokenOfNodesListEntryIsSkipped() {
        AiProperties.Executor executor = new AiProperties.Executor();
        executor.setNodes("node-a=shared-token");
        executor.setToken("shared-token");
        executor.setNodeName("node-legacy");

        List<NodeEntry> entries = AiExecutorNodeConfig.resolve(executor);

        assertThat(entries).containsExactly(new NodeEntry("node-a", "shared-token"));
    }

    @Test
    void resolveHandlesNullExecutorAndEmptyConfiguration() {
        assertThat(AiExecutorNodeConfig.resolve(null)).isEmpty();
        assertThat(AiExecutorNodeConfig.resolve(new AiProperties.Executor())).isEmpty();
    }

    @Test
    void toStringNeverContainsToken() {
        NodeEntry entry = new NodeEntry("node-a", "super-secret-token");

        assertThat(entry.toString()).isEqualTo("NodeEntry[name=node-a]")
                .doesNotContain("super-secret-token");
    }

    @Test
    void propertiesExposeNodesWithEmptyDefault() {
        AiProperties properties = new AiProperties();

        assertThat(properties.getExecutor().getNodes()).isEmpty();

        properties.getExecutor().setNodes("node-a=token-a");
        assertThat(properties.getExecutor().getNodes()).isEqualTo("node-a=token-a");
    }
}
