package com.steadtrack.ai.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobRequest;
import com.steadtrack.ai.dto.AiDtos.CreateBugFromJobResponse;
import com.steadtrack.ai.dto.AiDtos.LinkBugToJobsRequest;
import com.steadtrack.ai.dto.AiDtos.LinkedAiJobsResponse;
import com.steadtrack.ai.dto.AiDtos.LinkedBugSummary;
import com.steadtrack.ai.dto.AiDtos.SimilarErrorsResponse;
import com.steadtrack.ai.service.AiJobBugLinkService;
import com.steadtrack.ai.service.AiJobService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * {@link AiJobController} 异常单 BUG 关联接口 HTTP 契约单测（STEADTRACK-73）。
 *
 * <p>独立校验路由映射、HTTP 状态码（新建 201 / 幂等重放 200）、{@code Idempotency-Key}
 * 请求头透传与响应字段结构，无需依赖外部容器即可执行。</p>
 */
@ExtendWith(MockitoExtension.class)
class AiJobControllerBugLinkTest {

    @Mock
    private AiJobService jobService;
    @Mock
    private AiJobBugLinkService bugLinkService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        AiJobController controller = new AiJobController(jobService, bugLinkService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @Test
    void similarErrorsReturnsSuggestedPayloadAndFingerprint() throws Exception {
        SimilarErrorsResponse response = new SimilarErrorsResponse(
                57L, 10L, "STEADTRACK", "SteadTrack", "CODING", "AI 开发",
                "AI_PIPELINE_FAILED", "a1b2c3d4e5f60718",
                "WriteAllText 锁冲突",
                "[AI 异常][CODING/AI_PIPELINE_FAILED] WriteAllText 锁冲突",
                "## 异常概览",
                "major", "P1", true, true, false, List.of(), List.of());
        when(bugLinkService.findSimilarErrors(eq(57L), eq(25), any())).thenReturn(response);

        mockMvc.perform(get("/api/v1/ai-jobs/57/similar-errors").param("limit", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.errorFingerprint").value("a1b2c3d4e5f60718"))
                .andExpect(jsonPath("$.data.suggestedSeverity").value("major"))
                .andExpect(jsonPath("$.data.suggestedPriority").value("P1"));
    }

    @Test
    void createBugReturns201OnCreateAnd200OnIdempotentReplay() throws Exception {
        LinkedBugSummary bug = new LinkedBugSummary(
                900L, "STEADTRACK-88", "STEADTRACK", "修复锁冲突", "待办", "todo", false);
        CreateBugFromJobResponse created = new CreateBugFromJobResponse(
                bug, List.of(57L, 58L), List.of(), "a1b2c3d4e5f60718", false);
        CreateBugFromJobResponse replayed = new CreateBugFromJobResponse(
                bug, List.of(57L, 58L), List.of(), "a1b2c3d4e5f60718", true);

        when(bugLinkService.createBugFromJob(eq(57L), any(CreateBugFromJobRequest.class),
                eq("idem-key-1"), any()))
                .thenReturn(created)
                .thenReturn(replayed);

        String body = """
                {
                  "title": "修复锁冲突",
                  "description": "脱敏详情",
                  "severity": "major",
                  "priority": "P1",
                  "linkJobIds": [57, 58],
                  "takeoverLinked": false
                }
                """;

        mockMvc.perform(post("/api/v1/ai-jobs/57/create-bug")
                        .header("Idempotency-Key", "idem-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.bug.itemKey").value("STEADTRACK-88"))
                .andExpect(jsonPath("$.data.idempotentReplay").value(false));

        mockMvc.perform(post("/api/v1/ai-jobs/57/create-bug")
                        .header("Idempotency-Key", "idem-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bug.itemKey").value("STEADTRACK-88"))
                .andExpect(jsonPath("$.data.idempotentReplay").value(true));
    }

    @Test
    void linkBugAndLinkedAiJobsEndpointsWork() throws Exception {
        LinkedBugSummary bug = new LinkedBugSummary(
                900L, "STEADTRACK-88", "STEADTRACK", "修复锁冲突", "处理中", "doing", false);
        when(bugLinkService.linkExistingBug(eq(57L), any(LinkBugToJobsRequest.class), any()))
                .thenReturn(new CreateBugFromJobResponse(
                        bug, List.of(58L), List.of(), "a1b2c3d4e5f60718", false));

        mockMvc.perform(post("/api/v1/ai-jobs/57/link-bug")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bugItemKey\":\"STEADTRACK-88\",\"linkJobIds\":[58]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bug.itemKey").value("STEADTRACK-88"))
                .andExpect(jsonPath("$.data.linkedJobIds[0]").value(58));

        when(bugLinkService.listLinkedAiJobs(eq("STEADTRACK-88"), any()))
                .thenReturn(new LinkedAiJobsResponse(
                        "STEADTRACK-88", "已完成", "done", true, true, 1, List.of()));

        mockMvc.perform(get("/api/v1/work-items/STEADTRACK-88/linked-ai-jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bugItemKey").value("STEADTRACK-88"))
                .andExpect(jsonPath("$.data.bugCompleted").value(true))
                .andExpect(jsonPath("$.data.retryableCount").value(1));

        verify(bugLinkService).listLinkedAiJobs(eq("STEADTRACK-88"), any());
    }
}
