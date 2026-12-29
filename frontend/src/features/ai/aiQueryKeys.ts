// SPDX-License-Identifier: MIT
/** AI 自动化查询键（STEADTRACK-31 / STEADTRACK-34）。独立文件，避免与其它需求的 queryKeys 改动冲突。 */
export const aiKeys = {
  projectConfig: (projectKey: string) => ['ai', 'projects', projectKey, 'config'] as const,
  projectWorkspace: (projectKey: string) =>
    ['ai', 'projects', projectKey, 'workspace'] as const,
  itemConfig: (itemKey: string) => ['ai', 'work-items', itemKey, 'config'] as const,
  itemJobs: (itemKey: string) => ['ai', 'work-items', itemKey, 'jobs'] as const,
  workItemLinkedAiJobs: (itemKey: string) =>
    ['ai', 'work-items', itemKey, 'linked-ai-jobs'] as const,
  job: (jobId: string) => ['ai', 'jobs', jobId] as const,
  similarErrors: (jobId: string) => ['ai', 'jobs', jobId, 'similar-errors'] as const,
  globalConfig: () => ['ai', 'global-config'] as const,
  allJobs: (key: string) => ['ai', 'all-jobs', 'list', key] as const,
  jobSummary: (key: string) => ['ai', 'all-jobs', 'summary', key] as const,
}
