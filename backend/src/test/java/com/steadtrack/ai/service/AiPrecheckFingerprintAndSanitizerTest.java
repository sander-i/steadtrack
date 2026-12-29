package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.workitem.domain.WorkItem;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 预检指纹失效与脱敏单测（STEADTRACK-31 §5.3/§9）。
 */
class AiPrecheckFingerprintAndSanitizerTest {

    private final AiPrecheckFingerprint fingerprint = new AiPrecheckFingerprint();
    private final AiSanitizer sanitizer = new AiSanitizer();

    @Test
    void fingerprintChangesWhenProtectedFieldsChange() {
        WorkItem item = item();
        String original = fingerprint.itemFingerprint(item);
        assertThat(original).hasSize(64);
        assertThat(fingerprint.isStale(item, Map.of("itemFingerprint", original))).isFalse();

        item.setTitle("新标题");
        assertThat(fingerprint.isStale(item, Map.of("itemFingerprint", original))).isTrue();

        WorkItem sameLabelsDifferentOrder = item();
        sameLabelsDifferentOrder.setLabels(new String[] {"b", "a"});
        WorkItem reordered = item();
        reordered.setLabels(new String[] {"a", "b"});
        assertThat(fingerprint.itemFingerprint(sameLabelsDifferentOrder))
                .isEqualTo(fingerprint.itemFingerprint(reordered));
    }

    @Test
    void fingerprintStaleWhenSnapshotMissingOrFingerprintInvalid() {
        WorkItem item = item();
        assertThat(fingerprint.isStale(item, null)).isTrue();
        assertThat(fingerprint.isStale(item, Map.of())).isTrue();
        assertThat(fingerprint.isStale(item, Map.of("itemFingerprint", "wrong"))).isTrue();
    }

    @Test
    void fingerprintCoversTypeParentEstimateAndDescription() {
        String base = fingerprint.itemFingerprint(item());
        WorkItem changed = item();
        changed.setDescription("另一段描述");
        assertThat(fingerprint.itemFingerprint(changed)).isNotEqualTo(base);
        changed = item();
        changed.setType("BUG");
        assertThat(fingerprint.itemFingerprint(changed)).isNotEqualTo(base);
        changed = item();
        changed.setParentId(99L);
        assertThat(fingerprint.itemFingerprint(changed)).isNotEqualTo(base);
        changed = item();
        changed.setEstimateHours(BigDecimal.valueOf(8));
        assertThat(fingerprint.itemFingerprint(changed)).isNotEqualTo(base);
    }

    @Test
    void sanitizerMasksTokensPasswordsAndSensitiveKeys() {
        String masked = sanitizer.mask("Authorization: Bearer abc.def.ghi "
                + "token=plain-secret steadtrack_pat_12345 glpat-abcdef password: Pass@123");
        assertThat(masked).doesNotContain("abc.def.ghi", "plain-secret", "steadtrack_pat_12345",
                "glpat-abcdef", "Pass@123");
        assertThat(masked).contains("Authorization: ***", "steadtrack_***", "glpat-***",
                "token=***", "password: ***");

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("executorToken", "raw-token");
        nested.put("Authorization", "Bearer xyz");
        nested.put("nested", Map.of("dbPassword", "p@ss", "note", "token=abc"));
        nested.put("list", List.of("glpat-listsecret", Map.of("api_key", "k")));
        Map<String, Object> result = sanitizer.maskMap(nested);
        assertThat(result.get("executorToken")).isEqualTo("***");
        assertThat(result.get("Authorization")).isEqualTo("***");
        assertThat(String.valueOf(result.get("nested"))).doesNotContain("p@ss", "abc");
        assertThat(String.valueOf(result.get("list"))).doesNotContain("glpat-listsecret");
        assertThat(sanitizer.maskAndTrim("1234567890", 4)).isEqualTo("1234");
        assertThat(sanitizer.maskAndTrim(null, 4)).isNull();
    }

    @Test
    void sanitizerMasksQuotedEnvJsonSecretsAndBasicAuth() {
        String raw = "Authorization: Basic dXNlcjpwYXNz "
                + "DB_PASSWORD=\"SuperSecretPass99\" "
                + "MY_SECRET='single-quoted-secret' "
                + "{\"access_token\": \"json-tok-123\", \"api_key\": \"json-key-456\"}";
        String masked = sanitizer.mask(raw);
        assertThat(masked).doesNotContain(
                "dXNlcjpwYXNz",
                "SuperSecretPass99",
                "single-quoted-secret",
                "json-tok-123",
                "json-key-456");
    }

    private static WorkItem item() {
        WorkItem item = new WorkItem();
        item.setId(1L);
        item.setProjectId(2L);
        item.setItemKey("PAY-1");
        item.setType("REQUIREMENT");
        item.setTitle("标题");
        item.setDescription("描述\n验收标准：通过");
        item.setLabels(new String[] {"a", "b"});
        item.setEstimateHours(BigDecimal.valueOf(2));
        return item;
    }
}
