// SPDX-License-Identifier: MIT
/**
 * 工作项 API（P3 / P4）。
 *
 * 后端 Long 一律序列化为字符串：id / stateId / assigneeId / reporterId / version /
 * parentId 均按 string 处理；分页 total / page / size 为 number。
 * PATCH 必须携带 `If-Match: "<version>"`，版本冲突返回 409 + code 4003。
 */
import { request } from '@/api/client'
import type { PageResult, StateCategory } from '@/api/types'
import type { IterationRefRecord } from '@/api/iterations'

export type WorkItemType = 'REQUIREMENT' | 'BUG' | 'TASK'
export type WorkItemPriority = 'P0' | 'P1' | 'P2' | 'P3'
export type WorkItemSeverity = 'blocker' | 'critical' | 'major' | 'minor'

/** 列表排序字段（与后端 LIST_SORTS 白名单一致；看板排序见 BoardSort）。 */
export type ItemSortField =
  | 'updatedAt'
  | 'createdAt'
  | 'priority'
  | 'dueDate'
  | 'itemKey'
  | 'state'

/** 列表排序（默认值 `updatedAt,desc` 不写入 URL）。 */
export type ItemSort = `${ItemSortField},${'asc' | 'desc'}`

/** 事件 field 取值（架构 §5.6 / 阶段计划 P3、P4）。 */
export type WorkItemEventField =
  | 'created'
  | 'state_id'
  | 'title'
  | 'description'
  | 'priority'
  | 'severity'
  | 'assignee_id'
  | 'module'
  | 'labels'
  | 'estimate_hours'
  | 'start_date'
  | 'due_date'
  | 'affected_scope'
  | 'fix_version'
  | 'parent_id'
  | 'iteration_id'
  | 'milestone_id'
  | 'verification'
  | 'external_link'
  | 'deleted'
  | 'restored'
  | 'stage_effort'
  | 'stage_effort_rollup'

/** WorkItemResponse（P3 字段 + P4 新增 7 个）。 */
export interface WorkItemResponse {
  id: string
  itemKey: string
  projectKey: string
  /** M6：项目名称（跨项目列表 / 全局搜索）。 */
  projectName?: string
  seq: string
  type: WorkItemType
  title: string
  description: string
  stateId: string
  stateName: string
  stateCategory: StateCategory
  /** STEADTRACK-20：当前状态是否为 BUG 验收状态（「待验证」）。 */
  stateVerification: boolean
  priority: WorkItemPriority
  severity: WorkItemSeverity | null
  assigneeId: string | null
  assigneeName: string | null
  assigneeAvatarUrl: string | null
  reporterId: string
  reporterName: string
  module: string | null
  labels: string[]
  estimateHours: number | null
  startDate: string | null
  dueDate: string | null
  affectedScope: string | null
  fixVersion: string | null
  version: string
  closedAt: string | null
  createdAt: string
  updatedAt: string
  deletedAt: string | null
  parentId: string | null
  parentKey: string | null
  parentTitle: string | null
  /** STEADTRACK-18：父链（根 → 直接父）；无父项时为空数组。 */
  parentChain: ParentChainNode[]
  childDone: number
  childTotal: number
  childPercent: number
  commentCount: number
  /** M3-2：所属迭代 / 里程碑；未归属为 null。 */
  iterationId: string | null
  iterationName: string | null
  milestoneId: string | null
  milestoneName: string | null
  /** M3-2：已登记工时合计（无记录为 0）。 */
  worklogHours: number
}

/**
 * 列表 / 看板筛选条件。URL key 与接口参数同名；多值字段用数组，
 * 序列化时展开为重复 key（`?type=BUG&type=TASK`）。
 */
export interface ItemFilter {
  type?: WorkItemType[]
  state?: string[]
  assignee?: string[]
  module?: string[]
  priority?: WorkItemPriority[]
  label?: string[]
  q?: string
  createdFrom?: string
  createdTo?: string
  dueFrom?: string
  dueTo?: string
  overdue?: boolean
  /** STEADTRACK-20：true = 只看待验证 BUG；false = 排除待验证。 */
  pendingVerification?: boolean
  /** M3-2：迭代 id 多值（OR），`none` 表示未归属。 */
  iteration?: string[]
  /** M3-2：里程碑 id 多值（OR），`none` 表示未归属。 */
  milestone?: string[]
  sort?: ItemSort
  page?: number
  size?: number
}

/** 列表查询参数（兼容 P3 仅分页的调用）。 */
export type WorkItemPageQuery = Pick<ItemFilter, 'page' | 'size'>

/** 筛选项候选值：count 为使用该值的工作项数。 */
export interface FacetValue {
  value: string
  count: number
}

/** 模块 / 标签筛选项候选（只统计未删除工作项）。 */
export interface WorkItemFacetsResponse {
  modules: FacetValue[]
  labels: FacetValue[]
}

/** WorkItemEventResponse。 */
export interface WorkItemEventResponse {
  id: string
  field: WorkItemEventField
  oldValue: string | null
  newValue: string | null
  actorId: string
  actorName: string
  at: string
}

export interface WorkItemCreatePayload {
  type: WorkItemType
  title: string
  description?: string | null
  assigneeId?: string | null
  priority?: WorkItemPriority
  module?: string | null
  labels?: string[]
  startDate?: string | null
  dueDate?: string | null
  estimateHours?: number | null
  severity?: WorkItemSeverity
  affectedScope?: string | null
  fixVersion?: string | null
  /** M3-2：所属迭代 / 里程碑；可空。 */
  iterationId?: string | null
  milestoneId?: string | null
}

/**
 * 部分更新：字段不出现 = 不改；出现且为 null = 清空。
 * title / stateId / priority / severity 不允许 null（契约）。
 */
export interface WorkItemPatchPayload {
  title?: string
  description?: string | null
  stateId?: string
  priority?: WorkItemPriority
  severity?: WorkItemSeverity
  assigneeId?: string | null
  module?: string | null
  /** 清空标签时按契约发送 null。 */
  labels?: string[] | null
  estimateHours?: number | null
  startDate?: string | null
  dueDate?: string | null
  affectedScope?: string | null
  fixVersion?: string | null
  /** P4：父项 id；null 表示移出父项。 */
  parentId?: string | null
  /** M3-2：所属迭代 / 里程碑；出现且 null = 清空。 */
  iterationId?: string | null
  milestoneId?: string | null
}

/** 409 + 4003 时 data 的结构。 */
export interface VersionConflictDetails {
  itemKey: string
  yourVersion: string | number
  currentVersion: string | number
  lastModifiedAt: string
}

// ---------------------------------------------------------------------------
// 父子关系（P4 / FR-ITEM-05，STEADTRACK-18 多级层级）
// ---------------------------------------------------------------------------

/** 父链节点：根 → 直接父。 */
export interface ParentChainNode {
  itemKey: string
  title: string
  type: WorkItemType
}

/** 子项 / 父项列表使用的精简摘要。 */
export interface WorkItemSummary {
  itemKey: string
  title: string
  type: WorkItemType
  stateId: string
  stateName: string
  stateCategory: StateCategory
  priority: WorkItemPriority
  /** 冻结契约包含 severity；后端当前实现可能不返回，按可选处理。 */
  severity?: WorkItemSeverity | null
  assigneeId: string | null
  assigneeName: string | null
  /** 后端实际返回的扩展字段，按可选处理，便于映射与展示。 */
  id?: string
  projectKey?: string
  assigneeAvatarUrl?: string | null
  reporterId?: string
  reporterName?: string
  dueDate?: string | null
  version?: string
  /** STEADTRACK-18：该子项自身子树的完成进度（叶子口径）。 */
  childDone: number
  childTotal: number
  childPercent: number
}

export interface ChildProgress {
  done: number
  total: number
  percent: number
}

export interface ChildrenResponse {
  parentKey: string
  parentType: WorkItemType
  /** 父项自身层级（根 = 1）。 */
  depth: number
  /** 允许的最大层级（默认 5）。 */
  maxDepth: number
  progress: ChildProgress
  list: WorkItemSummary[]
}

// ---------------------------------------------------------------------------
// 评论（P4 / FR-ITEM-06）
// ---------------------------------------------------------------------------

export interface CommentResponse {
  id: string
  itemKey: string
  authorId: string
  authorName: string
  authorAvatarUrl: string | null
  body: string
  edited: boolean
  editedAt: string | null
  createdAt: string
  updatedAt: string
  deleted: boolean
  deletedAt: string | null
  editable: boolean
}

// ---------------------------------------------------------------------------
// 批量（P4 / FR-ITEM-08）
// ---------------------------------------------------------------------------

export interface BatchChanges {
  stateId?: string
  assigneeId?: string | null
  priority?: WorkItemPriority
}

export interface BatchSuccess {
  itemKey: string
  version: string
}

export interface BatchFailure {
  itemKey: string
  code: number
  message: string
}

export interface BatchResult {
  success: BatchSuccess[]
  failed: BatchFailure[]
}

/** 批量上限（FR-ITEM-08）。 */
export const BATCH_LIMIT = 100

// ---------------------------------------------------------------------------
// 看板（P4 / FR-BOARD-01~03）
// ---------------------------------------------------------------------------

export type BoardSwimlane = 'none' | 'assignee' | 'module'
export type BoardSort = 'priority' | 'updatedAt' | 'dueDate'

export interface BoardState {
  id: string
  name: string
  category: StateCategory
  sort: number
}

export interface BoardColumn {
  stateId: string
  items: WorkItemResponse[]
  truncated?: boolean
}

export interface BoardLane {
  /** 负责人 ID / 模块名；未指派为 "none"；`swimlane=none` 时后端返回 null。 */
  key: string | null
  name: string
  avatarUrl: string | null
  total: number
  done: number
  estimateHours: number
  columns: BoardColumn[]
}

export interface BoardResponse {
  states: BoardState[]
  lanes: BoardLane[]
}

// ---------------------------------------------------------------------------
// 参数构造
// ---------------------------------------------------------------------------

function itemPath(itemKey: string): string {
  return `/work-items/${encodeURIComponent(itemKey)}`
}

/** 去空、去 undefined；数组保持数组，由 axios `indexes: null` 展开为重复 key。 */
export function buildItemFilterParams(filter: ItemFilter): Record<string, unknown> {
  const params: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(filter)) {
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (Array.isArray(value)) {
      const cleaned = value.filter((entry) => entry !== '')
      if (cleaned.length > 0) {
        params[key] = cleaned
      }
      continue
    }
    params[key] = value
  }
  return params
}

// ---------------------------------------------------------------------------
// 工作项
// ---------------------------------------------------------------------------

export function listWorkItems(
  projectKey: string,
  filter: ItemFilter,
): Promise<PageResult<WorkItemResponse>> {
  return request<PageResult<WorkItemResponse>>({
    url: `/projects/${encodeURIComponent(projectKey)}/work-items`,
    method: 'GET',
    params: buildItemFilterParams(filter),
  }).then((res) => res.data)
}

export function listWorkItemFacets(projectKey: string): Promise<WorkItemFacetsResponse> {
  return request<WorkItemFacetsResponse>({
    url: `/projects/${encodeURIComponent(projectKey)}/work-items/facets`,
    method: 'GET',
  }).then((res) => res.data)
}

export function createWorkItem(
  projectKey: string,
  payload: WorkItemCreatePayload,
): Promise<WorkItemResponse> {
  return request<WorkItemResponse>({
    url: `/projects/${encodeURIComponent(projectKey)}/work-items`,
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function fetchWorkItem(itemKey: string): Promise<WorkItemResponse> {
  return request<WorkItemResponse>({
    url: itemPath(itemKey),
    method: 'GET',
  }).then((res) => res.data)
}

export function patchWorkItem(
  itemKey: string,
  payload: WorkItemPatchPayload,
  version: string,
): Promise<WorkItemResponse> {
  return request<WorkItemResponse>({
    url: itemPath(itemKey),
    method: 'PATCH',
    headers: { 'If-Match': `"${version}"` },
    data: payload,
  }).then((res) => res.data)
}

export function deleteWorkItem(itemKey: string): Promise<void> {
  return request<void>({
    url: itemPath(itemKey),
    method: 'DELETE',
  }).then(() => undefined)
}

export function restoreWorkItem(itemKey: string): Promise<WorkItemResponse> {
  return request<WorkItemResponse>({
    url: `${itemPath(itemKey)}/restore`,
    method: 'POST',
  }).then((res) => res.data)
}

export function listWorkItemEvents(
  itemKey: string,
  query: WorkItemPageQuery,
): Promise<PageResult<WorkItemEventResponse>> {
  return request<PageResult<WorkItemEventResponse>>({
    url: `${itemPath(itemKey)}/events`,
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// 外部链接（STEADTRACK-33）
// ---------------------------------------------------------------------------

/** 工作项外部链接（后端 Long 序列化为字符串；source / resolveStatus 可能为空）。 */
export interface ExternalLinkResponse {
  id: string
  system: string
  linkType: string
  externalId: string
  /** 始终非空：已解析为 Docmost 真实标题，否则为锚文本 / 路径 / 默认标题回退。 */
  title: string
  url: string
  source: string | null
  resolveStatus: string | null
}

export function getExternalLinks(itemKey: string): Promise<ExternalLinkResponse[]> {
  return request<ExternalLinkResponse[]>({
    url: `${itemPath(itemKey)}/external-links`,
    method: 'GET',
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// BUG 验收（STEADTRACK-20）
// ---------------------------------------------------------------------------

export type VerificationConclusion = 'PASS' | 'FAIL'

/** 验证记录（后端 Long 均序列化为字符串）。 */
export interface VerificationResponse {
  id: string
  verifierId: string
  verifierName: string | null
  verifierAvatarUrl: string | null
  conclusion: VerificationConclusion
  environment: string | null
  version: string | null
  note: string | null
  evidenceUrl: string | null
  stateId: string
  enteredAt: string
  durationSeconds: number
  createdAt: string
}

export interface VerificationCreatePayload {
  conclusion: VerificationConclusion
  environment?: string | null
  version?: string | null
  note?: string | null
  evidenceUrl?: string | null
}

export interface VerificationResultResponse {
  item: WorkItemResponse
  verification: VerificationResponse
}

export interface VerificationStatsResponse {
  total: number
  passed: number
  failed: number
  passRate: number | null
  avgDurationHours: number | null
}

export function listVerifications(
  itemKey: string,
  query: WorkItemPageQuery = { page: 1, size: 20 },
): Promise<PageResult<VerificationResponse>> {
  return request<PageResult<VerificationResponse>>({
    url: `${itemPath(itemKey)}/verifications`,
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

export function submitVerification(
  itemKey: string,
  payload: VerificationCreatePayload,
  version: string,
): Promise<VerificationResultResponse> {
  return request<VerificationResultResponse>({
    url: `${itemPath(itemKey)}/verification`,
    method: 'POST',
    headers: { 'If-Match': `"${version}"` },
    data: payload,
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// 父子关系
// ---------------------------------------------------------------------------

export function listChildren(itemKey: string): Promise<ChildrenResponse> {
  return request<ChildrenResponse>({
    url: `${itemPath(itemKey)}/children`,
    method: 'GET',
  }).then((res) => res.data)
}

/** 工作项自身及全部后代挂载的去重迭代（需求聚合读取）。 */
export function listWorkItemIterations(itemKey: string): Promise<IterationRefRecord[]> {
  return request<IterationRefRecord[]>({
    url: `${itemPath(itemKey)}/iterations`,
    method: 'GET',
  }).then((res) => res.data)
}

export function addChild(itemKey: string, childKey: string): Promise<ChildrenResponse> {
  return request<ChildrenResponse>({
    url: `${itemPath(itemKey)}/children`,
    method: 'POST',
    data: { childKey },
  }).then((res) => res.data)
}

export function removeChild(itemKey: string, childKey: string): Promise<void> {
  return request<void>({
    url: `${itemPath(itemKey)}/children/${encodeURIComponent(childKey)}`,
    method: 'DELETE',
  }).then(() => undefined)
}

// ---------------------------------------------------------------------------
// 评论
// ---------------------------------------------------------------------------

export function listComments(
  itemKey: string,
  query: WorkItemPageQuery,
): Promise<PageResult<CommentResponse>> {
  return request<PageResult<CommentResponse>>({
    url: `${itemPath(itemKey)}/comments`,
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

export function createComment(itemKey: string, body: string): Promise<CommentResponse> {
  return request<CommentResponse>({
    url: `${itemPath(itemKey)}/comments`,
    method: 'POST',
    data: { body },
  }).then((res) => res.data)
}

export function updateComment(commentId: string, body: string): Promise<CommentResponse> {
  return request<CommentResponse>({
    url: `/comments/${encodeURIComponent(commentId)}`,
    method: 'PATCH',
    data: { body },
    // 4021（超过 5 分钟）由评论组件给出专用文案，不重复弹全局错误。
    silentBusinessCodes: [4021],
  }).then((res) => res.data)
}

export function deleteComment(commentId: string): Promise<void> {
  return request<void>({
    url: `/comments/${encodeURIComponent(commentId)}`,
    method: 'DELETE',
  }).then(() => undefined)
}

// ---------------------------------------------------------------------------
// 批量
// ---------------------------------------------------------------------------

export function batchUpdateItems(
  projectKey: string,
  itemKeys: string[],
  changes: BatchChanges,
): Promise<BatchResult> {
  return request<BatchResult>({
    url: '/work-items/batch',
    method: 'POST',
    data: { projectKey, itemKeys, changes },
    // 部分失败时后端返回 HTTP 200 + code 4031，data 仍是结果明细。
    acceptBusinessCodes: [4031],
  }).then((res) => res.data)
}

// ---------------------------------------------------------------------------
// 看板
// ---------------------------------------------------------------------------

export function fetchBoard(
  projectKey: string,
  filter: ItemFilter,
  swimlane: BoardSwimlane,
  sort: BoardSort,
): Promise<BoardResponse> {
  // page / size / sort 属于列表专用；看板排序由独立参数控制。
  const params = buildItemFilterParams({
    type: filter.type,
    state: filter.state,
    assignee: filter.assignee,
    module: filter.module,
    priority: filter.priority,
    label: filter.label,
    q: filter.q,
    createdFrom: filter.createdFrom,
    createdTo: filter.createdTo,
    dueFrom: filter.dueFrom,
    dueTo: filter.dueTo,
    overdue: filter.overdue,
    iteration: filter.iteration,
    milestone: filter.milestone,
  })
  params.swimlane = swimlane
  params.sort = sort
  return request<BoardResponse>({
    url: `/projects/${encodeURIComponent(projectKey)}/board`,
    method: 'GET',
    params,
  }).then((res) => res.data)
}