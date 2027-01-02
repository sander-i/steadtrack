package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.domain.AiModels.ExecutorEnrollCode;
import com.steadtrack.ai.domain.AiModels.ExecutorNode;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreateRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollCodeCreatedResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollGuideResponse;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollRequest;
import com.steadtrack.ai.dto.AiDtos.ExecutorEnrollResponse;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.ConflictException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AiExecutorEnrollServiceTest {

    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);
    private static final SteadTrackPrincipal ADMIN =
            new SteadTrackPrincipal(1L, "admin", true);
    private static final SteadTrackPrincipal MEMBER =
            new SteadTrackPrincipal(2L, "user", false);

    private AiConfigService configService;
    private AiRepository repository;
    private AiRuntimeSettings runtimeSettings;
    private AiAuditService auditService;
    private AiExecutorEnrollService service;

    @BeforeEach
    void setUp() {
        configService = mock(AiConfigService.class);
        repository = mock(AiRepository.class);
        runtimeSettings = mock(AiRuntimeSettings.class);
        auditService = mock(AiAuditService.class);
        when(runtimeSettings.heartbeatIntervalSeconds()).thenReturn(15);
        when(runtimeSettings.leaseSeconds()).thenReturn(120);
        service = new AiExecutorEnrollService(configService, repository, runtimeSettings,
                auditService, "https://steadtrack.example.com");
    }

    @Test
    void createEnrollCodeRejectsNonAdmin() {
        assertThatThrownBy(() -> service.createEnrollCode(
                new ExecutorEnrollCodeCreateRequest("win-runner-01", 30, 1),
                MEMBER, "https://steadtrack.example.com"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.AI_PERMISSION_DENIED);

        verify(repository, never()).insertEnrollCode(
                anyString(), anyString(), any(), anyInt(), any(), anyLong());
    }

    @Test
    void createEnrollCodeStoresHashOnlyAndReturnsPrompt() {
        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        when(repository.insertEnrollCode(hashCaptor.capture(), anyString(), eq("win-runner-01"),
                eq(1), any(OffsetDateTime.class), eq(1L)))
                .thenAnswer(inv -> new ExecutorEnrollCode(
                        10L, inv.getArgument(1), "win-runner-01", "ACTIVE", 1, 0,
                        inv.getArgument(4), 1L, null, null, null, now));

        ExecutorEnrollCodeCreatedResponse created = service.createEnrollCode(
                new ExecutorEnrollCodeCreateRequest("win-runner-01", 30, 1),
                ADMIN, "https://steadtrack.example.com/");

        assertThat(created.code()).startsWith("STEADTRACK-");
        assertThat(hashCaptor.getValue())
                .hasSize(64)
                .isEqualTo(AiExecutorRegistry.hashToken(created.code()))
                .isNotEqualTo(created.code());
        assertThat(created.enrollUrl()).isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll");
        assertThat(created.guideUrl())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll/guide");
        assertThat(created.promptText())
                .contains(created.code())
                .contains(created.enrollUrl())
                .contains("win-runner-01")
                .contains("steadtrack.enroll.code")
                .contains("steadtrack.enroll.agents")
                .contains("capabilities.hostname", "os.hostname()")
                .contains("steadtrack.enabled")
                .contains("steadtrack.base_url");
    }

    @Test
    void createEnrollCodeUsesConfiguredPublicBaseUrlWhenRequestBaseUrlMissing() {
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        when(repository.insertEnrollCode(anyString(), anyString(), eq("win-runner-01"),
                eq(1), any(OffsetDateTime.class), eq(1L)))
                .thenAnswer(inv -> new ExecutorEnrollCode(
                        11L, inv.getArgument(1), "win-runner-01", "ACTIVE", 1, 0,
                        inv.getArgument(4), 1L, null, null, null, now));

        ExecutorEnrollCodeCreatedResponse created = service.createEnrollCode(
                new ExecutorEnrollCodeCreateRequest("win-runner-01", 30, 1),
                ADMIN, " ");

        assertThat(created.steadtrackBaseUrl()).isEqualTo("https://steadtrack.example.com");
        assertThat(created.enrollUrl())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll");
    }

    @Test
    void enrollCreatesNodeAndConsumesCode() {
        String plainCode = "STEADTRACK-ABCD-EFGH-JKLM-NPQR";
        String codeHash = AiExecutorRegistry.hashToken(plainCode);
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);
        ExecutorEnrollCode active = new ExecutorEnrollCode(
                12L, "STEADTRACK-ABCD…", "auto-host", "ACTIVE", 1, 0,
                now.plusMinutes(30), 1L, null, null, null, now);

        when(repository.findEnrollCodeByHashForUpdate(codeHash)).thenReturn(Optional.of(active));
        when(repository.findNodeByName("my-agent")).thenReturn(Optional.empty());

        ArgumentCaptor<String> tokenHashCaptor = ArgumentCaptor.forClass(String.class);
        when(repository.insertExecutorNode(eq("my-agent"), tokenHashCaptor.capture(), anyMap()))
                .thenReturn(new ExecutorNode(88L, "my-agent", "OFFLINE", Map.of(), null, 0, false));
        when(repository.incrementEnrollCodeUsed(12L, 88L))
                .thenReturn(Optional.of(new ExecutorEnrollCode(
                        12L, "STEADTRACK-ABCD…", "auto-host", "USED", 1, 1,
                        now.plusMinutes(30), 1L, 88L, "my-agent", now, now)));

        ExecutorEnrollResponse response = service.enroll(new ExecutorEnrollRequest(
                plainCode.toLowerCase(),
                "my-agent",
                "claude-code-cli",
                "WIN-DEV",
                "windows-amd64",
                "1.0.0",
                Map.of("stages", java.util.List.of("CODING"))),
                "https://steadtrack.example.com");

        assertThat(response.nodeId()).isEqualTo(88L);
        assertThat(response.nodeName()).isEqualTo("my-agent");
        assertThat(response.nodeToken()).hasSizeGreaterThanOrEqualTo(32);
        assertThat(tokenHashCaptor.getValue())
                .isEqualTo(AiExecutorRegistry.hashToken(response.nodeToken()));
        assertThat(response.envSnippet())
                .contains("STEADTRACK_BASE_URL=https://steadtrack.example.com")
                .contains("STEADTRACK_EXECUTOR_NODE_NAME=my-agent")
                .contains("STEADTRACK_EXECUTOR_TOKEN=" + response.nodeToken())
                .contains("HEARTBEAT_INTERVAL_SECONDS=15");
        assertThat(response.daemonShUrl())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll/daemon.sh");
        assertThat(response.daemonPs1Url())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll/daemon.ps1");
        assertThat(response.heartbeatIntervalSeconds()).isEqualTo(15);
        assertThat(response.leaseSeconds()).isEqualTo(120);
        verify(repository).insertEnrollRedemption(12L, 88L);
        verify(repository).incrementEnrollCodeUsed(12L, 88L);
    }

    @Test
    void enrollRejectsExpiredOrRevokedOrExhaustedCode() {
        String plainCode = "STEADTRACK-2222-3333-4444-5555";
        String codeHash = AiExecutorRegistry.hashToken(plainCode);
        OffsetDateTime now = OffsetDateTime.now(SHANGHAI);

        ExecutorEnrollCode expired = new ExecutorEnrollCode(
                1L, "STEADTRACK-2222…", null, "ACTIVE", 1, 0,
                now.minusMinutes(1), 1L, null, null, null, now.minusMinutes(31));
        when(repository.findEnrollCodeByHashForUpdate(codeHash)).thenReturn(Optional.of(expired));
        assertThatThrownBy(() -> service.enroll(
                new ExecutorEnrollRequest(plainCode, "n1", null, null, null, null, null),
                "https://steadtrack.example.com"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("过期");
        verify(repository).markEnrollCodeExpired(1L);

        ExecutorEnrollCode revoked = new ExecutorEnrollCode(
                2L, "STEADTRACK-2222…", null, "REVOKED", 1, 0,
                now.plusMinutes(10), 1L, null, null, null, now);
        when(repository.findEnrollCodeByHashForUpdate(codeHash)).thenReturn(Optional.of(revoked));
        assertThatThrownBy(() -> service.enroll(
                new ExecutorEnrollRequest(plainCode, "n1", null, null, null, null, null),
                "https://steadtrack.example.com"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("撤销");

        ExecutorEnrollCode used = new ExecutorEnrollCode(
                3L, "STEADTRACK-2222…", null, "USED", 1, 1,
                now.plusMinutes(10), 1L, 10L, "old", now, now);
        when(repository.findEnrollCodeByHashForUpdate(codeHash)).thenReturn(Optional.of(used));
        assertThatThrownBy(() -> service.enroll(
                new ExecutorEnrollRequest(plainCode, "n1", null, null, null, null, null),
                "https://steadtrack.example.com"))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("最大使用次数");
    }

    @Test
    void buildGuideReturnsSupportedClientsAndSteps() {
        ExecutorEnrollGuideResponse guide = service.buildGuide("https://steadtrack.example.com");
        assertThat(guide.mode()).isEqualTo("PULL_ENROLL");
        assertThat(guide.supportedClients())
                .contains("regent", "Claude Code CLI (deprecated)", "ZCode (deprecated)",
                        "DeepSeek Harness (deprecated)", "Antigravity (deprecated)");
        assertThat(guide.enrollEndpoint()).isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll");
        assertThat(guide.daemonShEndpoint())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll/daemon.sh");
        assertThat(guide.daemonPs1Endpoint())
                .isEqualTo("https://steadtrack.example.com/api/v1/ai/executor/enroll/daemon.ps1");
        assertThat(guide.requestSchema().get("capabilities").toString())
                .contains("白名单 13 字段", "platform/hostname");
        assertThat(guide.steps()).anySatisfy(step -> assertThat(step)
                .contains("capabilities.hostname", "os.hostname()", "agents[]", "255"));
    }

    @Test
    void loadDaemonScriptsReturnsShellAndPowerShellContent() {
        String sh = service.loadDaemonScript("sh");
        assertThat(sh).contains("/api/v1/ai/executor/heartbeat").contains("HEARTBEAT_INTERVAL_SECONDS");

        String ps1 = service.loadDaemonScript("ps1");
        assertThat(ps1).contains("/api/v1/ai/executor/heartbeat").contains("HEARTBEAT_INTERVAL_SECONDS");
    }
}
