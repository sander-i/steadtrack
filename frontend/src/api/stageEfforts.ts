// SPDX-License-Identifier: MIT
/**
 * 阶段工时 API（STEADTRACK-32）。
 *
 * 仅 REQUIREMENT 支持；返回固定 7 阶段与开发含自测汇总。
 * 后端 Long 一律序列化为字符串：id / userId / aiJobId / version 按 string 处理；
 * 工时字段为 number | null（未填不伪造 0）。
 * 更新人工工时必须携带 `If-Match: "<version>"`，版本冲突返回 409 + 8006。
 */
import { request } from '@/api/client'

export type StageKey =
  | 'REQUIREMENT_REVIEW'
  | 'REQUIREMENT_ANALYSIS'
  | 'DEVELOPMENT'
  | 'SELF_TEST'
  | 'INTEGRATION_TEST'
  | 'QUALITY_CHECK'
  | 'PRODUCT_ACCEPTANCE'

export type StageAssigneeType = 'HUMAN' | 'AI'
export type StageEffortSource = 'MANUAL' | 'AI_AUTO'

export interface StageEffortRecord {
  id: string
  assigneeType: StageAssigneeType
  userId: string | null
  userName: string | null
  executorName: string | null
  baseEstimatedHours: number | null
  bufferHours: number | null
  estimatedHours: number | null
  actualHours: number | null
  source: StageEffortSource
  aiJobId: string | null
  note: string | null
  editable: boolean
  version: string
  createdAt: string
  updatedAt: string
}

export interface StageEffortTotal {
  estimatedHours: number | null
  actualHours: number | null
  missingEstimateCount: number
  missingActualCount: number
}

export interface StageEffortStage {
  stage: StageKey
  label: string
  rollupIncludes?: StageKey[] | null
  rolledInto?: StageKey | null
  records: StageEffortRecord[]
  totals: StageEffortTotal
  effectiveTotals?: StageEffortTotal | null
  humanTotals: StageEffortTotal
  aiTotals: StageEffortTotal
}

export interface StageEffortTopTotals extends StageEffortTotal {
  developmentEffectiveTotals: StageEffortTotal | null
  humanTotals: StageEffortTotal
  aiTotals: StageEffortTotal
}

export interface StageEffortResponse {
  itemKey: string
  stages: StageEffortStage[]
  totals: StageEffortTopTotals
}

export interface StageHumanUpdatePayload {
  baseEstimatedHours: number | null
  bufferHours: number | null
  actualHours: number | null
  note: string | null
}

/** 409 + 8006 时 data 的结构（版本号为 JSON number）。 */
export interface StageEffortConflictDetails {
  itemKey: string
  stage: StageKey
  userId: string
  yourVersion: number
  currentVersion: number
  lastModifiedAt: string
}

const STAGE_EFFORT_BUSINESS_CODES = [
  3003, 4002, 8001, 8002, 8003, 8004, 8005, 8006, 8007, 8008, 8009,
]

function stageEffortsPath(itemKey: string): string {
  return `/work-items/${encodeURIComponent(itemKey)}/stage-efforts`
}

function stagePath(itemKey: string, stage: StageKey): string {
  return `${stageEffortsPath(itemKey)}/${encodeURIComponent(stage)}`
}

export function fetchStageEfforts(itemKey: string): Promise<StageEffortResponse> {
  return request<StageEffortResponse>({
    url: stageEffortsPath(itemKey),
    method: 'GET',
  }).then((res) => res.data)
}

/**
 * 批量指派阶段成员：重复成员由后端幂等去重；任一非法成员整批拒绝 8007。
 * 返回该阶段全部有效人工记录。
 */
export function assignStageMembers(
  itemKey: string,
  stage: StageKey,
  userIds: string[],
): Promise<StageEffortRecord[]> {
  return request<StageEffortRecord[]>({
    url: `${stagePath(itemKey, stage)}/assignments`,
    method: 'POST',
    data: { userIds },
    // 弹窗内联展示业务校验错误，避免同时弹全局 toast。
    silentBusinessCodes: STAGE_EFFORT_BUSINESS_CODES,
  }).then((res) => res.data)
}

export function updateStageHuman(
  itemKey: string,
  stage: StageKey,
  userId: string,
  payload: StageHumanUpdatePayload,
  version: string,
): Promise<StageEffortRecord> {
  return request<StageEffortRecord>({
    url: `${stagePath(itemKey, stage)}/human/${encodeURIComponent(userId)}`,
    method: 'PUT',
    headers: { 'If-Match': `"${version}"` },
    data: payload,
    silentBusinessCodes: STAGE_EFFORT_BUSINESS_CODES,
  }).then((res) => res.data)
}

export function removeStageHuman(
  itemKey: string,
  stage: StageKey,
  userId: string,
): Promise<void> {
  return request<void>({
    url: `${stagePath(itemKey, stage)}/human/${encodeURIComponent(userId)}`,
    method: 'DELETE',
    silentBusinessCodes: STAGE_EFFORT_BUSINESS_CODES,
  }).then(() => undefined)
}

/** AI 记录不可手工编辑 / 移除；保留调用入口便于按契约接收 8005。 */
export function rejectStageAiWrite(itemKey: string, stage: StageKey): Promise<void> {
  return request<void>({
    url: `${stagePath(itemKey, stage)}/ai`,
    method: 'PUT',
  }).then(() => undefined)
}
