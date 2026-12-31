package com.steadtrack.apitoken.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.apitoken.domain.ApiToken;
import com.steadtrack.apitoken.repository.ApiTokenMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ApiTokenAuthenticationPort;
import com.steadtrack.common.security.ApiTokenIdentity;
import com.steadtrack.common.security.ApiTokenScope;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link ApiTokenService} 的签发 / 鉴权 / 吊销单测；SQL 行为由集成测试覆盖。
 */
class ApiTokenServiceTest {

    private static final long USER_ID = 7L;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private ApiTokenMapper mapper;
    private UserQueryPort userQueryPort;
    private ApiTokenService service;

    @BeforeEach
    void setUp() {
        mapper = org.mockito.Mockito.mock(ApiTokenMapper.class);
        userQueryPort = org.mockito.Mockito.mock(UserQueryPort.class);
        service = new ApiTokenService(mapper, userQueryPort, ZONE.getId());
    }

    @Test
    void createStoresHashAndReturnsRawTokenOnce() throws Exception {
        ApiTokenService.IssuedApiToken issued = service.create(USER_ID, " CI Agent ",
                List.of("workitem:read", "workitem:write", "workitem:read"), null);

        assertThat(issued.raw()).startsWith(ApiTokenAuthenticationPort.PREFIX);
        assertThat(issued.raw()).hasSize(ApiTokenAuthenticationPort.PREFIX.length() + 43);
        assertThat(issued.token().getTokenHash()).isEqualTo(sha256Hex(issued.raw()));
        assertThat(issued.token().getTokenHash()).isNotEqualTo(issued.raw());
        assertThat(issued.token().getTokenPrefix()).startsWith(ApiTokenAuthenticationPort.PREFIX);
        assertThat(issued.token().getName()).isEqualTo("CI Agent");
        assertThat(issued.token().getScopes())
                .containsExactly("workitem:read", "workitem:write");
        assertThat(issued.token().getExpiresAt())
                .isAfter(OffsetDateTime.now(ZONE).plusDays(89));
        assertThat(issued.token().getId()).isNotNull();

        ArgumentCaptor<ApiToken> captor = ArgumentCaptor.forClass(ApiToken.class);
        verify(mapper).insertToken(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo(USER_ID);
    }

    @Test
    void createRejectsInvalidInput() {
        assertThatThrownBy(() -> service.create(USER_ID, " ", List.of("workitem:read"), 30))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create(USER_ID, "a".repeat(65),
                List.of("workitem:read"), 30)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create(USER_ID, "x", List.of(), 30))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create(USER_ID, "x", List.of("unknown:scope"), 30))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未知的权限码");
        assertThatThrownBy(() -> service.create(USER_ID, "x", List.of("workitem:read"), 0))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create(USER_ID, "x", List.of("workitem:read"), 366))
                .isInstanceOf(BusinessException.class);
        verify(mapper, never()).insertToken(any());
    }

    @Test
    void authenticateReturnsIdentityAndTouchesUsage() {
        String raw = ApiTokenAuthenticationPort.PREFIX + "x".repeat(43);
        ApiToken token = activeToken();
        when(mapper.findActiveByHash(sha256Hex(raw))).thenReturn(token);
        when(userQueryPort.findById(USER_ID)).thenReturn(user(true, false));

        ApiTokenIdentity identity = service.authenticate(raw);

        assertThat(identity.userId()).isEqualTo(USER_ID);
        assertThat(identity.username()).isEqualTo("agent");
        assertThat(identity.systemAdmin()).isFalse();
        assertThat(identity.scopes()).containsExactlyInAnyOrder("workitem:read", "workitem:write");
        verify(mapper).touchLastUsed(token.getId());
    }

    @Test
    void authenticateAcceptsLegacyStridePrefix() {
        String raw = ApiTokenAuthenticationPort.LEGACY_PREFIX + "x".repeat(43);
        ApiToken token = activeToken();
        when(mapper.findActiveByHash(sha256Hex(raw))).thenReturn(token);
        when(userQueryPort.findById(USER_ID)).thenReturn(user(true, false));

        ApiTokenIdentity identity = service.authenticate(raw);

        assertThat(identity.userId()).isEqualTo(USER_ID);
        verify(mapper).touchLastUsed(token.getId());
    }

    @Test
    void authenticateRejectsMalformedOrUnknownToken() {
        assertThatThrownBy(() -> service.authenticate(null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.authenticate("short"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.authenticate(ApiTokenAuthenticationPort.PREFIX + "too-short"))
                .isInstanceOf(BusinessException.class);
        when(mapper.findActiveByHash(any())).thenReturn(null);
        assertThatThrownBy(() -> service.authenticate(
                ApiTokenAuthenticationPort.PREFIX + "x".repeat(43)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void authenticateRejectsExpiredToken() {
        ApiToken token = activeToken();
        token.setExpiresAt(OffsetDateTime.now(ZONE).minusMinutes(1));
        when(mapper.findActiveByHash(any())).thenReturn(token);

        assertThatThrownBy(() -> service.authenticate("whatever-token-value-0123456789"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已过期");
        verify(mapper, never()).touchLastUsed(any());
    }

    @Test
    void authenticateRejectsInactiveUser() {
        when(mapper.findActiveByHash(any())).thenReturn(activeToken());
        when(userQueryPort.findById(USER_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.authenticate(
                ApiTokenAuthenticationPort.PREFIX + "x".repeat(43)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("账号不可用");
    }

    @Test
    void authenticateRejectsTokenWithoutScopes() {
        ApiToken token = activeToken();
        token.setScopes(new String[0]);
        when(mapper.findActiveByHash(any())).thenReturn(token);
        when(userQueryPort.findById(USER_ID)).thenReturn(user(true, false));

        assertThatThrownBy(() -> service.authenticate(
                ApiTokenAuthenticationPort.PREFIX + "x".repeat(43)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未授予任何权限");
    }

    @Test
    void touchFailureDoesNotBreakAuthentication() {
        ApiToken token = activeToken();
        when(mapper.findActiveByHash(any())).thenReturn(token);
        when(userQueryPort.findById(USER_ID)).thenReturn(user(true, false));
        when(mapper.touchLastUsed(any())).thenThrow(new RuntimeException("db down"));

        ApiTokenIdentity identity = service.authenticate(
                ApiTokenAuthenticationPort.PREFIX + "x".repeat(43));

        assertThat(identity.userId()).isEqualTo(USER_ID);
    }

    @Test
    void listDelegatesToMapper() {
        when(mapper.selectByUser(USER_ID)).thenReturn(List.of(activeToken()));
        assertThat(service.list(USER_ID)).hasSize(1);
    }

    @Test
    void revokeMissingTokenIs404() {
        when(mapper.revoke(any(), anyLong())).thenReturn(0);
        assertThatThrownBy(() -> service.revoke(USER_ID, UUID.randomUUID()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.API_TOKEN_NOT_FOUND);
    }

    @Test
    void revokeExistingTokenSucceeds() {
        when(mapper.revoke(any(), anyLong())).thenReturn(1);
        service.revoke(USER_ID, UUID.randomUUID());
        verify(mapper).revoke(any(), anyLong());
    }

    private static ApiToken activeToken() {
        ApiToken token = new ApiToken();
        token.setId(UUID.randomUUID());
        token.setUserId(USER_ID);
        token.setName("agent");
        token.setScopes(new String[] {"workitem:read", "workitem:write"});
        token.setExpiresAt(OffsetDateTime.now(ZONE).plusDays(30));
        token.setCreatedAt(OffsetDateTime.now(ZONE));
        return token;
    }

    private static UserAuthSnapshot user(boolean active, boolean admin) {
        return new UserAuthSnapshot(USER_ID, "agent", "hash", "Agent", null, null, active, admin, 0);
    }

    private static String sha256Hex(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
