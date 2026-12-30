package com.steadtrack.integration.core.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link SecretRedactor} 敏感信息脱敏规则单元测试。
 */
class SecretRedactorTest {

    private final SecretRedactor redactor = new SecretRedactor();

    @Test
    void redactsCommonProviderTokenPrefixes() {
        String glpat = "glpat-" + "AbCdEf123456_xyz";
        String ghp = "ghp_" + "1234567890abcdef";
        String gho = "gho_" + "9876543210fedcba";
        String ghPat = "github_pat_" + "11AAAA_22BBBB";
        String sk = "sk-" + "proj_mock9999";

        String input = "tokens: " + glpat + ", " + ghp + ", " + gho + ", " + ghPat + ", " + sk;
        String output = redactor.redact(input);

        assertThat(output)
                .doesNotContain(glpat)
                .doesNotContain(ghp)
                .doesNotContain(gho)
                .doesNotContain(ghPat)
                .doesNotContain(sk)
                .isEqualTo("tokens: <REDACTED>, <REDACTED>, <REDACTED>, <REDACTED>, <REDACTED>");
    }

    @Test
    void redactsAuthHeadersAndUrlUserInfo() {
        String bearer = "Authorization: Bearer mock.jwt.value";
        assertThat(redactor.redact(bearer)).isEqualTo("Authorization: Bearer <REDACTED>");

        String basic = "Authorization: Basic dXNlcjpwYXNz";
        assertThat(redactor.redact(basic)).isEqualTo("Authorization: Basic <REDACTED>");

        String privateToken = "PRIVATE-TOKEN: custom-gitlab-value";
        assertThat(redactor.redact(privateToken)).isEqualTo("PRIVATE-TOKEN: <REDACTED>");

        String urlWithCreds = "https://alice:mockpass@git.example.com/group/repo.git";
        assertThat(redactor.redact(urlWithCreds))
                .isEqualTo("https://<REDACTED>:<REDACTED>@git.example.com/group/repo.git");
    }

    @Test
    void redactsJsonAndQuerySensitiveFields() {
        String json = "{\"token\":\"tok-123\",\"api_key\":\"ak-456\",\"password\":\"pw-789\",\"name\":\"steadtrack\"}";
        String redactedJson = redactor.redact(json);
        assertThat(redactedJson)
                .isEqualTo("{\"token\":\"<REDACTED>\",\"api_key\":\"<REDACTED>\",\"password\":\"<REDACTED>\",\"name\":\"steadtrack\"}");

        String query = "/api/v4/projects?private_key=pk999&access_token=at888&page=2";
        String redactedQuery = redactor.redact(query);
        assertThat(redactedQuery)
                .isEqualTo("/api/v4/projects?private_key=<REDACTED>&access_token=<REDACTED>&page=2");
    }

    @Test
    void replacesDynamicSecretsBeforeRegexAndIgnoresShortValues() {
        String dynamicLong = "dyn-opaque-val-7788";
        String dynamicShort = "abc";
        String input = "path=/items/" + dynamicLong + "?label=" + dynamicShort;

        String output = redactor.redact(input, List.of(dynamicLong, dynamicShort, "   "));
        assertThat(output)
                .doesNotContain(dynamicLong)
                .contains("path=/items/<REDACTED>?label=abc");
    }

    @Test
    void redactsSensitiveHeadersAndLeavesSafeHeadersReadable() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Authorization", List.of("Bearer mock-secret"));
        headers.put("X-Gitlab-Token", List.of("hook-secret"));
        headers.put("X-Hub-Signature-256", List.of("sha256=abcdef"));
        headers.put("Content-Type", List.of("application/json"));
        headers.put("X-Custom-Note", List.of("uses sk-mock1234"));

        Map<String, String> result = redactor.redactHeaders(headers);

        assertThat(result)
                .containsEntry("Authorization", "<REDACTED>")
                .containsEntry("X-Gitlab-Token", "<REDACTED>")
                .containsEntry("X-Hub-Signature-256", "<REDACTED>")
                .containsEntry("Content-Type", "application/json")
                .containsEntry("X-Custom-Note", "uses <REDACTED>");
    }
}
