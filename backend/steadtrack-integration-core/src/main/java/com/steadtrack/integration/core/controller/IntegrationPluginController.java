package com.steadtrack.integration.core.controller;

import com.steadtrack.common.api.ApiResponse;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.util.TraceIds;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.integration.core.dto.IntegrationDtos.PluginReloadResponse;
import com.steadtrack.integration.core.dto.IntegrationDtos.PluginUnloadResponse;
import com.steadtrack.integration.core.registry.Pf4jPluginRuntimeService;
import com.steadtrack.integration.core.registry.PluginRuntimeStatus;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 外部 PF4J 动态插件管理接口（仅系统管理员可访问）。
 */
@RestController
@RequestMapping("/api/v1/integrations/plugins")
public class IntegrationPluginController {

    private final Pf4jPluginRuntimeService pluginRuntimeService;

    public IntegrationPluginController(Pf4jPluginRuntimeService pluginRuntimeService) {
        this.pluginRuntimeService = pluginRuntimeService;
    }

    /** 查询当前已加载插件与 Provider 能力清单。 */
    @GetMapping
    public ApiResponse<List<PluginRuntimeStatus>> listPlugins(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        requireAdmin(principal);
        return ApiResponse.ok(pluginRuntimeService.listPluginStatuses());
    }

    /** 触发外部插件目录重新扫描与热切换。 */
    @PostMapping("/reload")
    public ApiResponse<PluginReloadResponse> reloadPlugins(
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        requireAdmin(principal);
        return ApiResponse.ok(new PluginReloadResponse(pluginRuntimeService.reloadFromDirectory()));
    }

    /** 优雅排空并卸载指定插件。 */
    @DeleteMapping("/{pluginId}")
    public ApiResponse<PluginUnloadResponse> unloadPlugin(
            @PathVariable String pluginId,
            @AuthenticationPrincipal SteadTrackPrincipal principal) {
        requireAdmin(principal);
        boolean drained = pluginRuntimeService.unloadPlugin(pluginId);
        return ApiResponse.ok(new PluginUnloadResponse(pluginId, drained));
    }

    private static void requireAdmin(SteadTrackPrincipal principal) {
        if (principal == null || !principal.systemAdmin()) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN.message());
        }
    }
}
