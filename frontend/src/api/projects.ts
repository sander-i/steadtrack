// SPDX-License-Identifier: MIT
/**
 * 项目、成员与状态配置 API（FR-PROJ-01~04）。
 *
 * 后端 Long 一律序列化为字符串，因此所有 id / userId / ownerId 均按 string 处理。
 */
import { request } from '@/api/client'
import type {
  PageResult,
  ProjectRole,
  ProjectStatus,
  StateCategory,
} from '@/api/types'

/** 项目列表 / 详情（ProjectResponse）。 */
export interface ProjectResponse {
  id: string
  key: string
  name: string
  description?: string | null
  ownerId: string
  ownerName: string
  ownerAvatarUrl?: string | null
  status: ProjectStatus
  /** STEADTRACK-20：BUG 验收四眼原则（默认 true，禁止修复人自验）。 */
  bugVerificationFourEyes: boolean
  archivedAt?: string | null
  createdAt: string
  updatedAt: string
  /** 统计列由后端聚合；缺失时前端显示「—」。 */
  memberCount?: number | null
  itemCount?: number | null
  doneItemCount?: number | null
}

export interface ProjectListQuery {
  /** `ALL` 表示不按状态过滤（后端支持）；缺省为 ACTIVE。 */
  status?: ProjectStatus | 'ALL'
  keyword?: string
  /** 仅返回当前用户参与的项目（系统管理员也生效）。 */
  mine?: boolean
  /** updatedAt / name / key + asc|desc。 */
  sort?: string
  page?: number
  size?: number
}

export interface ProjectCreatePayload {
  key: string
  name: string
  description?: string
  /** 留空时后端默认当前用户。 */
  ownerId?: string
}

export interface ProjectUpdatePayload {
  name?: string
  description?: string
  ownerId?: string
  /** STEADTRACK-20：四眼原则开关。 */
  bugVerificationFourEyes?: boolean
}

/** 成员（MemberResponse）。 */
export interface MemberResponse {
  userId: string
  username: string
  displayName: string
  avatarUrl?: string | null
  role: ProjectRole
  joinedAt: string
}

export interface MemberCreatePayload {
  userId: string
  role: ProjectRole
}

export interface MemberUpdatePayload {
  role: ProjectRole
}

/** 邀请候选用户（后端 UserCandidate，id 序列化为字符串）。 */
export interface InviteCandidate {
  userId: string
  username: string
  displayName: string
  avatarUrl?: string | null
}

export interface InviteCandidateQuery {
  keyword?: string
  limit?: number
}

/** 当前用户在项目内的角色（GET /projects/{key}/my-role）。 */
export interface ProjectRoleResponse {
  role: ProjectRole
}

/** 状态配置（StateResponse）。 */
export interface WorkflowStateResponse {
  id: string
  name: string
  category: StateCategory
  sort: number
  active: boolean
  /** STEADTRACK-20：是否为 BUG 验收状态（「待验证」）。 */
  verification: boolean
  itemCount?: number | null
}

export interface WorkflowStateCreatePayload {
  name: string
  category: StateCategory
  sort: number
  /** STEADTRACK-20：仅 doing 类别可标记，每个项目最多一个启用中的验收状态。 */
  verification?: boolean
}

export interface WorkflowStateUpdatePayload {
  name?: string
  sort?: number
  active?: boolean
  category?: StateCategory
  verification?: boolean
}

// ---------------------------------------------------------------------------
// 项目
// ---------------------------------------------------------------------------

export function listProjects(query: ProjectListQuery = {}): Promise<PageResult<ProjectResponse>> {
  return request<PageResult<ProjectResponse>>({
    url: '/projects',
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

export function createProject(payload: ProjectCreatePayload): Promise<ProjectResponse> {
  return request<ProjectResponse>({
    url: '/projects',
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function fetchProject(key: string): Promise<ProjectResponse> {
  return request<ProjectResponse>({
    url: `/projects/${key}`,
    method: 'GET',
  }).then((res) => res.data)
}

export function updateProject(key: string, payload: ProjectUpdatePayload): Promise<ProjectResponse> {
  return request<ProjectResponse>({
    url: `/projects/${key}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function archiveProject(key: string): Promise<void> {
  return request<void>({
    url: `/projects/${key}/archive`,
    method: 'POST',
  }).then(() => undefined)
}

// ---------------------------------------------------------------------------
// 项目角色 / 成员
// ---------------------------------------------------------------------------

export function fetchProjectRole(key: string): Promise<ProjectRoleResponse> {
  return request<ProjectRoleResponse>({
    url: `/projects/${key}/my-role`,
    method: 'GET',
  }).then((res) => res.data)
}

export function listMembers(key: string): Promise<MemberResponse[]> {
  return request<MemberResponse[]>({
    url: `/projects/${key}/members`,
    method: 'GET',
  }).then((res) => res.data)
}

/**
 * 邀请候选用户（GET /projects/{key}/invite-candidates）。
 *
 * 需要 MANAGE_MEMBER；非系统管理员的项目负责人也可调用。
 */
export function listInviteCandidates(
  key: string,
  query: InviteCandidateQuery = {},
): Promise<InviteCandidate[]> {
  return request<InviteCandidate[]>({
    url: `/projects/${key}/invite-candidates`,
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

export function addMember(key: string, payload: MemberCreatePayload): Promise<MemberResponse> {
  return request<MemberResponse>({
    url: `/projects/${key}/members`,
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateMember(
  key: string,
  userId: string,
  payload: MemberUpdatePayload,
): Promise<MemberResponse> {
  return request<MemberResponse>({
    url: `/projects/${key}/members/${userId}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function removeMember(key: string, userId: string): Promise<void> {
  return request<void>({
    url: `/projects/${key}/members/${userId}`,
    method: 'DELETE',
  }).then(() => undefined)
}

// ---------------------------------------------------------------------------
// 状态配置
// ---------------------------------------------------------------------------

export function listStates(key: string): Promise<WorkflowStateResponse[]> {
  return request<WorkflowStateResponse[]>({
    url: `/projects/${key}/states`,
    method: 'GET',
  }).then((res) => res.data)
}

export function createState(
  key: string,
  payload: WorkflowStateCreatePayload,
): Promise<WorkflowStateResponse> {
  return request<WorkflowStateResponse>({
    url: `/projects/${key}/states`,
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateState(
  key: string,
  stateId: string,
  payload: WorkflowStateUpdatePayload,
): Promise<WorkflowStateResponse> {
  return request<WorkflowStateResponse>({
    url: `/projects/${key}/states/${stateId}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function deleteState(key: string, stateId: string): Promise<void> {
  return request<void>({
    url: `/projects/${key}/states/${stateId}`,
    method: 'DELETE',
  }).then(() => undefined)
}
