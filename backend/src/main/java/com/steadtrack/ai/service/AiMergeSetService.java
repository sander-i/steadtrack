// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiMergeModels.Event;
import com.steadtrack.ai.domain.AiMergeModels.Member;
import com.steadtrack.ai.domain.AiMergeModels.MergeSet;
import com.steadtrack.ai.domain.AiMergeModels.SetStatus;
import com.steadtrack.ai.dto.AiMergeSetDtos.AiMergeSetCapabilities;
import com.steadtrack.ai.dto.AiMergeSetDtos.AiMergeSetDetailResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.AiMergeSetResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.EventResponse;
import com.steadtrack.ai.dto.AiMergeSetDtos.MemberResponse;
import com.steadtrack.ai.repository.AiMergeSetRepository;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 合并集只读查询服务（STEADTRACK-99 历史兼容）：写入口已全部迁往项目联合迭代发布台并停用，
 * 本类仅保留历史合并集分页列表与详情查询接口供兼容只读访问。
 */
@Service
public class AiMergeSetService {

    private static final Logger log = LoggerFactory.getLogger(AiMergeSetService.class);
    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> ALL_STATUSES = Set.of(
            SetStatus.INTEGRATING,
            SetStatus.NEEDS_RESOLUTION,
            SetStatus.VERIFYING,
            SetStatus.WAITING_HUMAN,
            SetStatus.WAITING_APPROVAL,
            SetStatus.READY,
            SetStatus.MERGING,
            SetStatus.MERGED,
            SetStatus.FAILED,
            SetStatus.SUPERSEDED,
            SetStatus.CANCELED);

    private final AiMergeSetRepository repository;
    private final AiConfigService configService;
    private final ProjectMapper projectMapper;
    private final ReleaseGitLabGateway releaseGitLabGateway;

    /**
     * 构造只读合并集查询服务。
     *
     * @param repository 历史合并集只读仓储
     * @param configService AI 配置与权限校验服务
     * @param projectMapper 项目查询 Mapper
     * @param releaseGitLabGateway 可选的发布域 GitLab 网关，用于探测历史基线是否前移
     */
    @Autowired
    public AiMergeSetService(AiMergeSetRepository repository,
            AiConfigService configService,
            ProjectMapper projectMapper,
            @Nullable ReleaseGitLabGateway releaseGitLabGateway) {
        this.repository = repository;
        this.configService = configService;
        this.projectMapper = projectMapper;
        this.releaseGitLabGateway = releaseGitLabGateway;
    }

    /**
     * 分页查询历史合并集列表（只读）。
     *
     * @param projectId 项目 ID（可空）
     * @param baseBranch 目标基线分支（可空）
     * @param statusCsv 逗号分隔的状态过滤（可空）
     * @param page 页码（从 1 开始）
     * @param size 每页大小
     * @param viewerUserId 查看人用户 ID
     * @param admin 是否系统管理员
     * @return 历史合并集分页结果
     */
    @Transactional(readOnly = true)
    public PageResult<AiMergeSetResponse> list(Long projectId, String baseBranch, String statusCsv,
            int page, int size, Long viewerUserId, boolean admin) {
        int safePage = Math.max(1, page);
        int safeSize = size <= 0 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        if (projectId != null) {
            requireManage(projectId);
        }
        List<String> statuses = parseStatusFilter(statusCsv);
        String branch = trimToNull(baseBranch);
        int offset = (safePage - 1) * safeSize;
        List<MergeSet> sets = repository.listSets(projectId, branch, statuses, viewerUserId, admin,
                safeSize, offset);
        long total = repository.countSets(projectId, branch, statuses, viewerUserId, admin);
        List<AiMergeSetResponse> list = new ArrayList<>();
        Map<Long, Boolean> manageCache = new HashMap<>();
        for (MergeSet set : sets) {
            List<Member> members = repository.listMembers(set.getId());
            boolean canManage = projectId != null || admin
                    || manageCache.computeIfAbsent(set.getProjectId(), this::canManageProject);
            list.add(toResponse(set, members, canManage));
        }
        return new PageResult<>(list, total, safePage, safeSize);
    }

    /**
     * 查询单个历史合并集详情（只读）。
     *
     * @param setId 合并集 ID
     * @param viewerUserId 查看人用户 ID
     * @param admin 是否系统管理员
     * @return 历史合并集详情
     */
    @Transactional(readOnly = true)
    public AiMergeSetDetailResponse get(long setId, Long viewerUserId, boolean admin) {
        MergeSet set = repository.findSet(setId).orElseThrow(() -> notFound(setId));
        requireManage(set.getProjectId());
        return detailOf(set);
    }

    private Project requireManage(long projectId) {
        configService.requireFeatureEnabled();
        Project project = projectMapper.findByIdActive(projectId);
        if (project == null) {
            throw new BusinessException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        configService.requireCanManage(project);
        return project;
    }

    private boolean canManageProject(long projectId) {
        Project project = projectMapper.findByIdActive(projectId);
        return project != null && configService.canManage(project);
    }

    private AiMergeSetDetailResponse detailOf(MergeSet set) {
        List<Member> members = repository.listMembers(set.getId());
        List<Event> events = repository.listEvents(set.getId());
        List<Long> leaf = repository.leafTaskItemIds(set.getId());
        boolean baseMoved = false;
        if (releaseGitLabGateway != null && set.getBaseBranch() != null) {
            try {
                String head = releaseGitLabGateway.getBranchHeadSha(
                        set.getProjectId(), set.getBaseBranch());
                baseMoved = head != null && set.getBaseSha() != null
                        && !head.equals(set.getBaseSha());
            } catch (RuntimeException ex) {
                log.debug("查询历史合并集基线 head 失败 setId={} err={}", set.getId(),
                        ex.getClass().getSimpleName());
            }
        }
        return toDetail(set, members, events, leaf, baseMoved);
    }

    private AiMergeSetResponse toResponse(MergeSet s, List<Member> members, boolean canManage) {
        String parentKey = relatedSetKey(s.getParentSetId());
        String supKey = relatedSetKey(s.getSupersededBySetId());
        List<MemberResponse> ms = toMemberResponses(members);
        return new AiMergeSetResponse(
                s.getId(), s.getProjectId(), s.getProjectKey(), s.getBaseBranch(), s.getBaseSha(),
                s.getBranchName(), s.getSetKey(), s.getHeadSha(), s.getStatus(), s.getParentSetId(),
                parentKey, s.getCreatedFromJobId(), s.getMrIid(), s.getMrUrl(),
                s.isApprovalRequired(), s.isApprovalGranted(), s.isAutoMerge(),
                s.getApprovalSha(), s.getApprovedBy(),
                s.getApprovedAt(), s.getApprovalNote(), s.getTestStatus(), s.getTestHeadSha(),
                s.getConflictAttempts(), s.getSupersededBySetId(), supKey, s.getFailureReason(),
                s.getCreatedBy(), s.getCreatedAt(), s.getUpdatedAt(), s.getMergedAt(), ms,
                readOnlyCapabilities(canManage));
    }

    private AiMergeSetDetailResponse toDetail(MergeSet s, List<Member> members, List<Event> events,
            List<Long> leafTaskItemIds, boolean baseMoved) {
        String parentKey = relatedSetKey(s.getParentSetId());
        String supKey = relatedSetKey(s.getSupersededBySetId());
        List<MemberResponse> ms = toMemberResponses(members);
        List<EventResponse> es = toEventResponses(events);
        List<Long> leaves = leafTaskItemIds == null ? new ArrayList<>() : new ArrayList<>(leafTaskItemIds);
        return new AiMergeSetDetailResponse(
                s.getId(), s.getProjectId(), s.getProjectKey(), s.getBaseBranch(), s.getBaseSha(),
                s.getBranchName(), s.getSetKey(), s.getHeadSha(), s.getStatus(), s.getParentSetId(),
                parentKey, s.getCreatedFromJobId(), s.getMrIid(), s.getMrUrl(),
                s.isApprovalRequired(), s.isApprovalGranted(), s.isAutoMerge(),
                s.getApprovalSha(), s.getApprovedBy(),
                s.getApprovedAt(), s.getApprovalNote(), s.getTestStatus(), s.getTestHeadSha(),
                s.getConflictAttempts(), s.getSupersededBySetId(), supKey, s.getFailureReason(),
                s.getCreatedBy(), s.getCreatedAt(), s.getUpdatedAt(), s.getMergedAt(), ms, es,
                leaves, baseMoved, readOnlyCapabilities(true));
    }

    private static AiMergeSetCapabilities readOnlyCapabilities(boolean canManage) {
        return new AiMergeSetCapabilities(canManage, false, false, false, false, false, false,
                false, false, false, List.of(), 0);
    }

    private String relatedSetKey(Long setId) {
        return setId == null ? null
                : repository.findSet(setId).map(MergeSet::getSetKey).orElse(null);
    }

    private static List<MemberResponse> toMemberResponses(List<Member> members) {
        List<MemberResponse> out = new ArrayList<>();
        if (members != null) {
            for (Member m : members) {
                out.add(MemberResponse.from(m));
            }
        }
        return out;
    }

    private static List<EventResponse> toEventResponses(List<Event> events) {
        List<EventResponse> out = new ArrayList<>();
        if (events != null) {
            for (Event e : events) {
                out.add(EventResponse.from(e));
            }
        }
        return out;
    }

    private static List<String> parseStatusFilter(String statusCsv) {
        List<String> result = new ArrayList<>();
        String s = trimToNull(statusCsv);
        if (s == null) {
            return result;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String part : s.split(",")) {
            String v = part.trim().toUpperCase(Locale.ROOT);
            if (!v.isEmpty() && ALL_STATUSES.contains(v)) {
                seen.add(v);
            }
        }
        result.addAll(seen);
        return result;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static BusinessException notFound(long setId) {
        return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                "AI_MERGE_SET_NOT_FOUND: 合并集 MS-" + setId + " 不存在", null, 404);
    }
}
