// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.steadtrack.project.api.IterationBranchPort;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ProjectWorkspaceInfo;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * {@link IterationBranchPort} 适配器：复用项目 workspace 配置与现有 GitLab 网关。
 */
@Service
public class IterationBranchAdapter implements IterationBranchPort {

    private final ReleaseQueueRepository repository;
    private final ReleaseGitLabGateway gateway;

    public IterationBranchAdapter(ReleaseQueueRepository repository,
            ReleaseGitLabGateway gateway) {
        this.repository = repository;
        this.gateway = gateway;
    }

    @Override
    public boolean repositoryConfigured(long projectId) {
        Optional<ProjectWorkspaceInfo> wsOpt = repository.findProjectWorkspace(projectId);
        if (wsOpt.isEmpty()) {
            return false;
        }
        ProjectWorkspaceInfo ws = wsOpt.get();
        return notBlank(ws.repositoryUrl()) || notBlank(ws.gitlabProjectId());
    }

    @Override
    public String resolveBranchHeadSha(long projectId, String branchName) {
        if (!notBlank(branchName)) {
            return null;
        }
        return gateway.getBranchHeadSha(projectId, branchName.trim());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
