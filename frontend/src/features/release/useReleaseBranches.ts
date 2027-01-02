// SPDX-License-Identifier: MIT
import { computed } from 'vue'
import { useQuery } from '@tanstack/vue-query'
import { listReleaseBranches } from '@/api/releases'
import { releaseKeys } from './releaseQueryKeys'

export function useReleaseBranches(
  projectKey: () => string,
  enabled: () => boolean = () => true,
  autoRefresh: () => boolean = () => false,
) {
  return useQuery({
    queryKey: computed(() => releaseKeys.branches(projectKey())),
    queryFn: () => listReleaseBranches(projectKey(), undefined, { silentError: true }),
    enabled: computed(() => Boolean(projectKey()) && enabled()),
    staleTime: 30_000,
    retry: false,
    // 分支列表最多涉及 20 次 GitLab 请求，降低相对队列的轮询频率。
    refetchInterval: computed(() => (autoRefresh() ? 60_000 : false)),
    refetchIntervalInBackground: false,
  })
}
