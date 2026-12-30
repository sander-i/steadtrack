// SPDX-License-Identifier: MIT
package com.steadtrack.ai.config;

import com.steadtrack.ai.config.AiProperties.Executor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 执行器节点配置解析（STEADTRACK-35）。
 *
 * <p>多节点配置格式：以逗号、分号或换行分隔的 {@code name=token}；忽略空白项；
 * {@code name} 与 {@code token} 均不能为空。重名节点以后出现者覆盖前者；不同节点名
 * 复用同一 token 时保留先出现者并跳过后者，避免 {@code token_hash} 唯一约束与认证歧义。</p>
 *
 * <p>旧单节点配置（{@code token + node-name}）仍作为回退来源：与 {@code nodes} 合并时
 * {@code nodes} 优先，同名或同 token 的旧配置会被忽略。任何日志和 {@link NodeEntry}
 * 的 {@code toString()} 都不包含 token 明文或哈希。</p>
 */
public final class AiExecutorNodeConfig {

    private static final Logger log = LoggerFactory.getLogger(AiExecutorNodeConfig.class);
    private static final String SEPARATORS = "[,;\\r\\n]+";

    private AiExecutorNodeConfig() {
    }

    /** 单个执行器节点配置条目；toString 只输出节点名，避免 token 进入日志。 */
    public record NodeEntry(String name, String token) {

        @Override
        public String toString() {
            return "NodeEntry[name=" + name + "]";
        }
    }

    /** 解析 {@code nodes} 多节点配置字符串（不含旧单节点回退）。 */
    public static List<NodeEntry> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] parts = raw.split(SEPARATORS);
        Map<String, NodeEntry> accepted = new LinkedHashMap<>();
        Map<String, String> tokenOwners = new LinkedHashMap<>();
        for (int i = 0; i < parts.length; i++) {
            String item = parts[i].trim();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq < 0) {
                log.warn("Skipping AI executor node entry #{}: missing '='", i);
                continue;
            }
            String name = item.substring(0, eq).trim();
            String token = item.substring(eq + 1).trim();
            if (name.isEmpty() || token.isEmpty()) {
                log.warn("Skipping AI executor node entry #{}: empty name or token", i);
                continue;
            }
            String owner = tokenOwners.get(token);
            if (owner != null && !owner.equals(name)) {
                log.warn("Skipping AI executor node '{}': token already assigned to '{}'", name,
                        owner);
                continue;
            }
            NodeEntry existing = accepted.get(name);
            if (existing != null) {
                // 同名后者覆盖：解除旧 token 的占用（若新 token 与旧 token 相同则保持不变）。
                if (!existing.token().equals(token)) {
                    tokenOwners.remove(existing.token());
                }
                accepted.remove(name);
            }
            accepted.put(name, new NodeEntry(name, token));
            tokenOwners.put(token, name);
        }
        return List.copyOf(accepted.values());
    }

    /**
     * 合并 {@code nodes} 多节点配置与旧的 {@code token + node-name} 单节点配置。
     *
     * <p>优先级：{@code nodes} 条目优先；旧配置仅在节点名和 token 都未被占用时追加，
     * 否则跳过并仅记录节点名。</p>
     */
    public static List<NodeEntry> resolve(Executor executor) {
        if (executor == null) {
            return List.of();
        }
        List<NodeEntry> entries = new ArrayList<>(parse(executor.getNodes()));
        String legacyToken = executor.getToken();
        if (legacyToken == null || legacyToken.isBlank()) {
            return List.copyOf(entries);
        }
        String legacyName = executor.getNodeName();
        String token = legacyToken.trim();
        if (entries.stream().anyMatch(entry -> entry.name().equals(legacyName))) {
            log.warn("Ignoring legacy AI executor config for node '{}': node is in nodes list",
                    legacyName);
            return List.copyOf(entries);
        }
        if (entries.stream().anyMatch(entry -> entry.token().equals(token))) {
            log.warn("Ignoring legacy AI executor config for node '{}': token already used by "
                    + "another node", legacyName);
            return List.copyOf(entries);
        }
        entries.add(new NodeEntry(legacyName, token));
        return List.copyOf(entries);
    }
}
