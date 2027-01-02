package com.steadtrack.integration.core.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.Etag;
import com.steadtrack.integration.core.binding.CicdTriggerPolicyService;
import com.steadtrack.integration.core.binding.ProjectIntegrationBindingService;
import com.steadtrack.integration.core.dto.IntegrationDtos.BindingResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.CicdPolicyResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.CreateBindingRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpdateBindingRequest;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpsertCicdPolicyRequest;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目级集成绑定与 CI/CD 触发权限策略接口。
 */
@RestController
@RequestMapping("/api/v1/projects/{key}/integrations")
public class ProjectIntegrationController {

    private final ProjectIntegrationBindingService bindingService;
    private final CicdTriggerPolicyService cicdPolicyService;

    public ProjectIntegrationController(
            ProjectIntegrationBindingService bindingService,
            CicdTriggerPolicyService cicdPolicyService) {
        this.bindingService = bindingService;
        this.cicdPolicyService = cicdPolicyService;
    }

    @GetMapping("/bindings")
    public ApiResponse<List<BindingResponse>> listBindings(
            @PathVariable String key,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(bindingService.listByProject(key, principal).stream()
                .map(BindingResponse::from).toList());
    }

    @PostMapping("/bindings")
    public ResponseEntity<ApiResponse<BindingResponse>> createBinding(
            @PathVariable String key,
            @Valid @RequestBody CreateBindingRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        BindingResponse created = BindingResponse.from(bindingService.create(key, request, principal));
        return ResponseEntity.status(HttpStatus.CREATED)
                .eTag(Etag.format(created.version()))
                .body(ApiResponse.ok(created));
    }

    @PatchMapping("/bindings/{id}")
    public ResponseEntity<ApiResponse<BindingResponse>> updateBinding(
            @PathVariable String key,
            @PathVariable long id,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @Valid @RequestBody UpdateBindingRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        long expectedVersion = Etag.parse(ifMatch);
        BindingResponse updated = BindingResponse.from(
                bindingService.update(key, id, expectedVersion, request, principal));
        return ResponseEntity.ok()
                .eTag(Etag.format(updated.version()))
                .body(ApiResponse.ok(updated));
    }

    @DeleteMapping("/bindings/{id}")
    public ApiResponse<Void> deleteBinding(
            @PathVariable String key,
            @PathVariable long id,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        bindingService.delete(key, id, principal);
        return ApiResponse.ok();
    }

    @GetMapping("/cicd-policies")
    public ApiResponse<List<CicdPolicyResponse>> listCicdPolicies(
            @PathVariable String key,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(cicdPolicyService.listByProject(key, principal).stream()
                .map(CicdPolicyResponse::from).toList());
    }

    @PutMapping("/cicd-policies")
    public ApiResponse<CicdPolicyResponse> upsertCicdPolicy(
            @PathVariable String key,
            @Valid @RequestBody UpsertCicdPolicyRequest request,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        return ApiResponse.ok(CicdPolicyResponse.from(
                cicdPolicyService.upsert(key, request, principal)));
    }
}
