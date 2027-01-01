// SPDX-License-Identifier: MIT
/**
 * 迭代与里程碑 API（M3-2 I-01/I-02，设计 §4.4）。
 *
 * 二者同属项目配置：读用 VIEW，写用 MANAGE_ITERATION。
 * 后端 Long 一律序列化为字符串，因此 id 按 string 处理；sort / itemTotal / itemDone
 * 为 number。名称项目内唯一（409 + 3014），ACTIVE 唯一（409 + 3015），
 * 仍被工作项引用不可删（409 + 3016）。
 */
import { request } from '@/api/client'

export type IterationStageCode =
  | 'DEV'
  | 'SELF_TEST'
  | 'INTEGRATION_TEST'
  | 'PRODUCT_ACCEPTANCE'
  | 'PRE_RELEASE_VERIFY'
  | 'GRAY'
  | 'RELEASED'

/** 后端阶段代码（固定七阶段，项目可启停）；保留 string 兼容未知阶段回显。 */
export type IterationStatus = IterationStageCode | (string & {})

/** 迭代关联工作项摘要（IterationWorkItemSummary）。 */
export interface IterationWorkItemSummary {
  id: string
  itemKey: string
  title: string
  type: string
}

/** 迭代响应（IterationResponse）。 */
export interface IterationRecord {
  id: string
  name: string
  goal: string | null
  status: IterationStatus
  statusLabel?: string | null
  baseBranch: string | null
  baseSha?: string | null
  startDate: string | null
  endDate: string | null
  sort: number
  itemTotal: number
  itemDone: number
  items?: IterationWorkItemSummary[]
  createdAt: string
  updatedAt: string
}

/** 工作项聚合挂载的迭代摘要（IterationRefResponse）。 */
export interface IterationRefRecord {
  id: string
  name: string
  status: IterationStatus
  baseBranch: string | null
}

/** 项目迭代阶段设置（IterationStageSettingResponse）。 */
export interface IterationStageSetting {
  stageCode: IterationStageCode | (string & {})
  label: string
  order: number
  enabled: boolean
}

export interface IterationStageSettingsRecord {
  version: string
  stages: IterationStageSetting[]
}

export interface IterationStageTogglePayload {
  stageCode: string
  enabled: boolean
}

/** 里程碑响应（MilestoneResponse）。 */
export interface MilestoneRecord {
  id: string
  name: string
  description: string | null
  dueDate: string | null
  reached: boolean
  reachedAt: string | null
  sort: number
  itemTotal: number
  itemDone: number
  createdAt: string
  updatedAt: string
}

export interface IterationCreatePayload {
  name: string
  goal?: string | null
  status?: IterationStatus
  baseBranch?: string | null
  itemIds?: string[]
  startDate?: string | null
  endDate?: string | null
  sort?: number
}

/** PATCH：字段不出现 = 不改；goal 传空串表示清空（服务端 trim 后存 NULL）。 */
export interface IterationUpdatePayload {
  name?: string
  goal?: string | null
  status?: IterationStatus
  baseBranch?: string | null
  itemIds?: string[]
  startDate?: string | null
  endDate?: string | null
  sort?: number
}

export interface MilestoneCreatePayload {
  name: string
  description?: string | null
  dueDate?: string | null
  sort?: number
}

/** PATCH：字段不出现 = 不改；description 传空串表示清空。 */
export interface MilestoneUpdatePayload {
  name?: string
  description?: string | null
  dueDate?: string | null
  reached?: boolean
  sort?: number
}

function projectPath(projectKey: string, segment: 'iterations' | 'milestones'): string {
  return `/projects/${encodeURIComponent(projectKey)}/${segment}`
}

// ---------------------------------------------------------------------------
// 迭代
// ---------------------------------------------------------------------------

export function listIterations(projectKey: string): Promise<IterationRecord[]> {
  return request<IterationRecord[]>({
    url: projectPath(projectKey, 'iterations'),
    method: 'GET',
  }).then((res) => res.data)
}

export function createIteration(
  projectKey: string,
  payload: IterationCreatePayload,
): Promise<IterationRecord> {
  return request<IterationRecord>({
    url: projectPath(projectKey, 'iterations'),
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateIteration(
  projectKey: string,
  id: string,
  payload: IterationUpdatePayload,
): Promise<IterationRecord> {
  return request<IterationRecord>({
    url: `${projectPath(projectKey, 'iterations')}/${encodeURIComponent(id)}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function deleteIteration(projectKey: string, id: string): Promise<void> {
  return request<void>({
    url: `${projectPath(projectKey, 'iterations')}/${encodeURIComponent(id)}`,
    method: 'DELETE',
  }).then(() => undefined)
}

// ---------------------------------------------------------------------------
// 迭代阶段设置（项目设置 · 迭代阶段）
// ---------------------------------------------------------------------------

function iterationStageSettingsPath(projectKey: string): string {
  return `/projects/${encodeURIComponent(projectKey)}/settings/iteration-stages`
}

export function listIterationStageSettings(
  projectKey: string,
): Promise<IterationStageSettingsRecord> {
  return request<IterationStageSettingsRecord>({
    url: iterationStageSettingsPath(projectKey),
    method: 'GET',
  }).then((res) => res.data)
}

/** PUT 使用读取时返回的 version 作为 If-Match 乐观锁版本。 */
export function updateIterationStageSettings(
  projectKey: string,
  version: string | number,
  stages: IterationStageTogglePayload[],
): Promise<IterationStageSettingsRecord> {
  return request<IterationStageSettingsRecord>({
    url: iterationStageSettingsPath(projectKey),
    method: 'PUT',
    headers: { 'If-Match': `"${String(version)}"` },
    data: { stages },
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// 里程碑
// ---------------------------------------------------------------------------

export function listMilestones(projectKey: string): Promise<MilestoneRecord[]> {
  return request<MilestoneRecord[]>({
    url: projectPath(projectKey, 'milestones'),
    method: 'GET',
  }).then((res) => res.data)
}

export function createMilestone(
  projectKey: string,
  payload: MilestoneCreatePayload,
): Promise<MilestoneRecord> {
  return request<MilestoneRecord>({
    url: projectPath(projectKey, 'milestones'),
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateMilestone(
  projectKey: string,
  id: string,
  payload: MilestoneUpdatePayload,
): Promise<MilestoneRecord> {
  return request<MilestoneRecord>({
    url: `${projectPath(projectKey, 'milestones')}/${encodeURIComponent(id)}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function deleteMilestone(projectKey: string, id: string): Promise<void> {
  return request<void>({
    url: `${projectPath(projectKey, 'milestones')}/${encodeURIComponent(id)}`,
    method: 'DELETE',
  }).then(() => undefined)
}
