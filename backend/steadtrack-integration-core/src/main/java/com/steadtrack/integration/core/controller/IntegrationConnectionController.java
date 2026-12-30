package com.steadtrack.integration.core.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import com.steadtrack.integration.core.connection.ConnectionService;
import com.steadtrack.integration.core.dto.IntegrationDtos.ConnectionCheckResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.ConnectionResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.CreateConnectionRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpdateConnectionRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpsertCredentialRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 集成连接实例与托管凭据管理接口。
 */
@RestController
@RequestMapping("/api/v1/integrations/connections")
public class IntegrationConnectionController {

    private final ConnectionService connectionService;

    public IntegrationConnectionController(ConnectionService connectionService) {
        this.connectionService = connectionService;
    }

    @GetMapping
    public ApiResponse<List<ConnectionResponse>> list(
            @RequestParam(required = false) String domain,
            @RequestParam(required = false) String vendor,
            @RequestParam(required = false) String projectKey,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        List<ConnectionResponse> items = connectionService.list(domain, vendor, projectKey, principal)
                .stream().map(ConnectionResponse::from).toList();
        return ApiResponse.ok(items);
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ConnectionResponse>> create(
            @Valid @RequestBody CreateConnectionRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ConnectionResponse created = ConnectionResponse.from(connectionService.create(request, principal));
        return ResponseEntity.status(HttpStatus.CREATED)
                .eTag(Etag.format(created.version()))
                .body(ApiResponse.ok(created));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<ConnectionResponse>> get(
            @PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        ConnectionResponse conn = ConnectionResponse.from(connectionService.get(id, principal));
        return ResponseEntity.ok()
                .eTag(Etag.format(conn.version()))
                .body(ApiResponse.ok(conn));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<ApiResponse<ConnectionResponse>> update(
            @PathVariable long id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody UpdateConnectionRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long expectedVersion = Etag.parse(ifMatch);
        ConnectionResponse updated = ConnectionResponse.from(
                connectionService.update(id, expectedVersion, request, principal));
        return ResponseEntity.ok()
                .eTag(Etag.format(updated.version()))
                .body(ApiResponse.ok(updated));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(
            @PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        connectionService.delete(id, principal);
        return ApiResponse.ok();
    }

    @PutMapping("/{id}/credential")
    public ApiResponse<Void> upsertCredential(
            @PathVariable long id,
            @Valid @RequestBody UpsertCredentialRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        connectionService.upsertCredential(id, request, principal);
        return ApiResponse.ok();
    }

    @PostMapping("/{id}/checks")
    public ApiResponse<ConnectionCheckResponse> checkConnection(
            @PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(connectionService.checkConnection(id, principal));
    }
}
