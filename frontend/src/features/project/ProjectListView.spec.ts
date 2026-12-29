// SPDX-License-Identifier: MIT
/* eslint-disable vue/one-component-per-file -- 单测内以局部桩组件替代 Element Plus */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import {
  computed,
  defineComponent,
  h,
  inject,
  nextTick,
  provide,
  type ComputedRef,
  type PropType,
} from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { createPinia, setActivePinia } from 'pinia'

const mocks = vi.hoisted(() => ({
  listProjects: vi.fn(),
  fetchProject: vi.fn(),
  createProject: vi.fn(),
  archiveProject: vi.fn(),
  fetchPreferences: vi.fn(),
  updateExtraPreferences: vi.fn(),
  listUsers: vi.fn(),
  routerPush: vi.fn(),
  routerReplace: vi.fn(),
  routeQuery: {} as Record<string, unknown>,
}))

vi.mock('@/api/projects', () => ({
  listProjects: mocks.listProjects,
  fetchProject: mocks.fetchProject,
  createProject: mocks.createProject,
  archiveProject: mocks.archiveProject,
}))

vi.mock('@/api/preferences', () => ({
  fetchPreferences: mocks.fetchPreferences,
  updateExtraPreferences: mocks.updateExtraPreferences,
}))

vi.mock('@/api/users', () => ({
  listUsers: mocks.listUsers,
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.routerPush, replace: mocks.routerReplace }),
  useRoute: () => ({ query: mocks.routeQuery }),
}))

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: { confirm: vi.fn() },
}))

import type { ProjectResponse } from '@/api/projects'
import { useAuthStore } from '@/stores/auth'
import ProjectListView from './ProjectListView.vue'

const tableRowsKey = Symbol('projectTableRows')

const ElTableStub = defineComponent({
  props: {
    data: { type: Array as PropType<ProjectResponse[]>, default: () => [] },
  },
  emits: ['row-click'],
  setup(props, { slots }) {
    provide(
      tableRowsKey,
      computed(() => props.data),
    )
    return () => h('div', { class: 'proj-table-stub' }, slots.default?.())
  },
})

const ElTableColumnStub = defineComponent({
  props: { label: { type: String, default: '' } },
  setup(props, { slots }) {
    const rows = inject<ComputedRef<ProjectResponse[]>>(tableRowsKey)
    return () =>
      h(
        'div',
        { class: 'column', 'data-label': props.label },
        (rows?.value ?? []).map((row) =>
          h(
            'div',
            { class: 'cell', 'data-row-key': row.key },
            slots.default?.({ row }),
          ),
        ),
      )
  },
})

const stubs = {
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-button': {
    props: ['disabled', 'loading', 'type'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-input': {
    props: ['modelValue', 'placeholder'],
    emits: ['update:modelValue', 'clear'],
    template: '<input :value="modelValue" :placeholder="placeholder" />',
  },
  'el-select': {
    props: ['modelValue'],
    emits: ['change'],
    template: '<div class="select"><slot /></div>',
  },
  'el-option': { template: '<div />' },
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  'el-avatar': { template: '<span class="avatar"><slot /></span>' },
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-dropdown': { template: '<div class="dropdown"><slot /><slot name="dropdown" /></div>' },
  'el-dropdown-menu': { template: '<div class="dropdown-menu"><slot /></div>' },
  'el-dropdown-item': { template: '<button class="dropdown-item"><slot /></button>' },
  'el-pagination': {
    name: 'ElPagination',
    props: ['currentPage', 'pageSize', 'pageSizes', 'size', 'layout', 'total'],
    emits: ['current-change', 'size-change'],
    template: '<div class="pagination" />',
  },
  'el-dialog': {
    props: ['modelValue'],
    template: '<div v-if="modelValue" class="dialog"><slot /><slot name="footer" /></div>',
  },
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { template: '<div class="form-item"><slot /></div>' },
  'el-alert': { template: '<div class="alert" />' },
}

function makeProject(overrides: Partial<ProjectResponse> = {}): ProjectResponse {
  return {
    id: 'p-1',
    key: 'STEADTRACK',
    name: 'SteadTrack平台',
    description: '研发协作与自动化平台',
    status: 'ACTIVE',
    bugVerificationFourEyes: true,
    ownerId: 'u-1',
    ownerName: '管理员',
    ownerAvatarUrl: null,
    memberCount: 6,
    itemCount: 20,
    doneItemCount: 15,
    createdAt: '2026-12-01T08:00:00Z',
    updatedAt: '2026-12-20T10:00:00Z',
    ...overrides,
  }
}

function mountView(systemAdmin = true): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const pinia = createPinia()
  setActivePinia(pinia)
  useAuthStore().user = {
    id: 'u-1',
    username: 'admin',
    displayName: '管理员',
    systemAdmin,
  }
  return mount(ProjectListView, {
    global: {
      plugins: [pinia, [VueQueryPlugin, { queryClient }]],
      stubs,
      directives: { loading: {} },
    },
  })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

describe('ProjectListView', () => {
  beforeEach(() => {
    mocks.listProjects.mockReset()
    mocks.fetchProject.mockReset()
    mocks.createProject.mockReset()
    mocks.archiveProject.mockReset()
    mocks.fetchPreferences.mockReset()
    mocks.updateExtraPreferences.mockReset()
    mocks.listUsers.mockReset()
    mocks.routerPush.mockReset()
    mocks.routerReplace.mockReset()
    mocks.routeQuery = {}

    mocks.fetchPreferences.mockResolvedValue({
      extra: { starredProjects: ['STEADTRACK'] },
    })
    mocks.listUsers.mockResolvedValue({ list: [], total: 0, page: 1, size: 20 })
    mocks.listProjects.mockImplementation((params?: { status?: string; size?: number }) => {
      if (params?.status === 'ARCHIVED') {
        return Promise.resolve({ list: [], total: 2, page: 1, size: params.size ?? 20 })
      }
      const list = [
        makeProject(),
        makeProject({
          id: 'p-2',
          key: 'PAY',
          name: '支付网关',
          itemCount: 10,
          doneItemCount: 5,
        }),
      ]
      return Promise.resolve({ list, total: 2, page: 1, size: params?.size ?? 20 })
    })
  })

  it('渲染 KPI 汇总条、SegmentedControl 页签、渐变项目徽标与统一分页器', async () => {
    const wrapper = mountView()
    await settle()

    expect(wrapper.find('[data-test="project-kpi-strip"]').exists()).toBe(true)
    // 「项目总数」为静态卡，「活跃项目」为唯一高亮的默认激活卡
    expect(wrapper.find('[data-test="project-kpi-total"]').classes()).toContain('is-static')
    expect(wrapper.find('[data-test="project-kpi-total"]').classes()).not.toContain('is-active')
    expect(wrapper.find('[data-test="project-kpi-active"]').classes()).toContain('is-active')
    expect(wrapper.find('[data-test="project-kpi-starred"]').classes()).not.toContain('is-active')

    // KPI 汇总数字正确：总数=活跃(2)+归档(2)=4，进行中工作项=(20-15)+(10-5)=10
    expect(wrapper.find('[data-test="project-kpi-total"]').text()).toContain('4')
    expect(wrapper.find('[data-test="project-kpi-open-items"]').text()).toContain('10')

    // 项目标识徽标包含柔和渐变且进度百分比渲染正确
    const keyBadge = wrapper.find('.proj-key')
    expect(keyBadge.exists()).toBe(true)
    expect(keyBadge.attributes('style')).toContain('linear-gradient')
    expect(wrapper.text()).toContain('75.0%')

    // 分页器统一使用 size="small" 与 sizes 切换器
    const pagination = wrapper.findComponent({ name: 'ElPagination' })
    expect(pagination.props('size')).toBe('small')
    expect(pagination.props('layout')).toContain('sizes')
  })

  it('通过 SegmentedControl 与 KPI 卡片切换视图写回 URL', async () => {
    const wrapper = mountView()
    await settle()

    await wrapper.find('[data-test="project-tab-archived"]').trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenCalledWith({
      query: { tab: 'archived', status: 'ARCHIVED' },
    })

    await wrapper.find('[data-test="project-kpi-starred"]').trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenLastCalledWith({
      query: { tab: 'starred' },
    })
  })

  it('有关键词时展示筛选胶囊，点击清除写回 URL', async () => {
    mocks.routeQuery = { keyword: 'PAY' }
    const wrapper = mountView()
    await settle()

    expect(wrapper.find('.proj-keyword-chip').text()).toContain('关键词：PAY')
    await wrapper.find('.proj-keyword-chip__clear').trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenCalledWith({ query: {} })
  })

  it('非管理员不显示新建项目按钮，空态正常展示提示', async () => {
    mocks.listProjects.mockResolvedValue({ list: [], total: 0, page: 1, size: 20 })
    const wrapper = mountView(false)
    await settle()

    expect(wrapper.text()).toContain('这里还没有项目')
    expect(wrapper.text()).not.toContain('新建项目')
  })
})
