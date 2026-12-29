// SPDX-License-Identifier: MIT
import { readdirSync, readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { mount } from '@vue/test-utils'
import { ElConfigProvider, ElOption, ElSelect } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { describe, expect, it } from 'vitest'
import { defineComponent, h, nextTick, ref } from 'vue'

const currentDir = dirname(fileURLToPath(import.meta.url))
const srcDir = resolve(currentDir, '..')

function collectVueFiles(dir: string): string[] {
  const result: string[] = []
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const fullPath = join(dir, entry.name)
    if (entry.isDirectory()) {
      result.push(...collectVueFiles(fullPath))
    } else if (entry.isFile() && entry.name.endsWith('.vue')) {
      result.push(fullPath)
    }
  }
  return result
}

describe('STEADTRACK-47 全局下拉框搜索与焦点外框样式验证', () => {
  it('真实 ElSelect 在 filterable + 中文 locale 下支持关键词实时过滤与无匹配提示', async () => {
    const steadTrackZhCn = {
      ...zhCn,
      el: {
        ...zhCn.el,
        select: {
          ...zhCn.el.select,
          noMatch: '无匹配项',
        },
      },
    }

    const Host = defineComponent({
      name: 'FilterableSelectHost',
      setup() {
        const selected = ref('')
        const options = [
          { value: 'STEADTRACK', label: 'STEADTRACK · SteadTrack研发平台' },
          { value: 'PAY', label: 'PAY · 支付网关' },
          { value: 'OPS', label: 'OPS · 运维控制台' },
        ]
        return () =>
          h(ElConfigProvider, { locale: steadTrackZhCn }, () =>
            h(
              ElSelect,
              {
                modelValue: selected.value,
                'onUpdate:modelValue': (val: string) => {
                  selected.value = val
                },
                filterable: true,
                clearable: true,
                teleported: false,
                placeholder: '全部项目',
              },
              () =>
                options.map((opt) =>
                  h(ElOption, { key: opt.value, label: opt.label, value: opt.value }),
                ),
            ),
          )
      },
    })

    const wrapper = mount(Host)
    await wrapper.get('.el-select__wrapper').trigger('click')
    await nextTick()

    const input = wrapper.get('input.el-select__input')
    await input.setValue('支付')
    await input.trigger('input')
    await nextTick()

    const visibleMatched = wrapper
      .findAll('.el-select-dropdown__item')
      .filter((item) => item.attributes('style')?.includes('display: none') !== true)
    expect(visibleMatched.map((item) => item.text())).toEqual(['PAY · 支付网关'])

    await input.setValue('不存在的项目关键词')
    await input.trigger('input')
    await nextTick()

    expect(wrapper.get('.el-select-dropdown__empty').text()).toBe('无匹配项')
    wrapper.unmount()
  })

  it('全仓业务组件不含原生 <select>，且不存在 <label> 直接包裹 <el-select>', () => {
    const vueFiles = collectVueFiles(srcDir)
    const nativeSelectHits: string[] = []
    const labelWrappedHits: string[] = []

    for (const file of vueFiles) {
      const source = readFileSync(file, 'utf8')
      if (/<select\b/i.test(source)) {
        nativeSelectHits.push(file)
      }
      if (/<label\b[^>]*>(?:(?!<\/label>)[\s\S])*?<el-select\b/i.test(source)) {
        labelWrappedHits.push(file)
      }
    }

    expect(nativeSelectHits).toEqual([])
    expect(labelWrappedHits).toEqual([])
  })

  it('全仓启用 filterable 的 <el-select> 其内部 <el-option> 均声明 label 以确保搜索生效', () => {
    const vueFiles = collectVueFiles(srcDir)
    const missingLabelHits: string[] = []

    for (const file of vueFiles) {
      const source = readFileSync(file, 'utf8')
      const selectBlocks = source.matchAll(/<el-select\b[^>]*\bfilterable\b[\s\S]*?<\/el-select>/g)
      for (const selectMatch of selectBlocks) {
        const options = selectMatch[0].matchAll(/<el-option\b[\s\S]*?>/g)
        for (const optMatch of options) {
          if (!/(?::|\b)label=/.test(optMatch[0])) {
            missingLabelHits.push(`${file}: ${optMatch[0].replace(/\s+/g, ' ')}`)
          }
        }
      }
    }

    expect(missingLabelHits).toEqual([])
  })

  it('主要长列表下拉框均启用 filterable，且全局 locale 配置无匹配文案', () => {
    const mainSource = readFileSync(join(srcDir, 'main.ts'), 'utf8')
    expect(mainSource).toContain("noMatch: '无匹配项'")

    const keyFiles = [
      'features/ai/AiAutomationPoolView.vue',
      'features/ai/AiGlobalConfigPanel.vue',
      'features/ai/ProjectAiConfigPanel.vue',
      'features/ai/ProjectWorkspacePanel.vue',
      'features/board/BoardView.vue',
      'features/notification/NotificationListView.vue',
      'features/project/ProjectBasicPanel.vue',
      'features/project/ProjectListView.vue',
      'features/project/ProjectMemberPanel.vue',
      'features/stats/StatsView.vue',
      'features/workitem/ItemDetailView.vue',
      'features/workitem/ItemFormDialog.vue',
      'features/workitem/ItemListView.vue',
      'features/workitem/ItemPeek.vue',
      'features/workitem/QuickCreateDialog.vue',
    ]

    for (const rel of keyFiles) {
      const source = readFileSync(join(srcDir, rel), 'utf8')
      expect(source, `${rel} 应包含启用 filterable 的 <el-select>`).toMatch(
        /<el-select\b[^>]*\bfilterable\b/s,
      )
      expect(source, `${rel} 应包含中文无匹配提示`).toContain('no-match-text="无匹配项"')
    }
  })

  it('全局焦点样式使用柔和焦点环并保留高对比度回退，且不抹除选择器边框', () => {
    const tokensCss = readFileSync(join(srcDir, 'styles/tokens.css'), 'utf8')
    const overridesScss = readFileSync(join(srcDir, 'styles/element-overrides.scss'), 'utf8')

    // 定义浅色边框与 2px 柔和焦点环令牌
    expect(tokensCss).toContain('--focus-border: color-mix(')
    expect(tokensCss).toContain('--focus-ring: 0 0 0 2px color-mix(')
    // 禁用全局生硬 outline，仅在 forced-colors 高对比度模式下保留系统轮廓
    expect(tokensCss).toMatch(/:focus\s*\{\s*outline:\s*none;\s*\}/)
    expect(tokensCss).toMatch(/:focus-visible\s*\{\s*outline:\s*none;\s*box-shadow:\s*var\(--focus-ring\);/)
    // 原生表单元素默认聚焦态须使用 :where() 保持低特异性，防止压制组件内嵌输入框的 box-shadow: none 造成双层框
    expect(tokensCss).toContain(
      ":where(input:not([type='checkbox']):not([type='radio']), textarea, select):focus-visible",
    )
    expect(tokensCss).toContain('@media (forced-colors: active)')

    // 防止 .el-tooltip__trigger:focus:not(:focus-visible) 覆盖 .el-select__wrapper / .el-input__wrapper / .el-button 的阴影与边框
    expect(overridesScss).toContain(
      '.el-tooltip__trigger:not(.el-select__wrapper):not(.el-input__wrapper):not(.el-button):focus:not(:focus-visible)',
    )
    expect(overridesScss).not.toMatch(
      /\.el-select__wrapper:focus,\s*\.el-select__wrapper:focus-visible,[\s\S]*?box-shadow:\s*none;/,
    )

    // 覆盖关键控件焦点态（按钮、输入框/选择器、日期编辑器、标签、分段控件、页签、分页、复选框/单选框/开关、日期单元格与浮层）
    expect(overridesScss).toContain('.el-button:not(.is-disabled):focus-visible')
    expect(overridesScss).toContain('.el-select__wrapper.is-focused')
    expect(overridesScss).toContain('.el-select__wrapper:not(.is-disabled):focus-visible')
    expect(overridesScss).toContain('.el-date-editor.is-focus .el-input__wrapper')
    expect(overridesScss).toContain('.el-range-editor.is-active:hover')
    expect(overridesScss).toContain('.el-tabs__item:focus-visible')
    expect(overridesScss).toContain('.el-tag:focus-visible')
    expect(overridesScss).toContain('.el-dialog:focus-visible')
    expect(overridesScss).toContain('.el-message-box:focus-visible')
    expect(overridesScss).toContain('.el-message-box__headerbtn:focus-visible')
    expect(overridesScss).toMatch(/\.el-radio-button__inner\s*\{[\s\S]*?outline:\s*none;/)
    expect(overridesScss).toContain('.el-date-table td.current:not(.disabled):focus-visible')
  })

  it('内嵌无边框原生输入框消除双层聚焦框', () => {
    const switcherSource = readFileSync(
      join(srcDir, 'features/project/ProjectSwitcher.vue'),
      'utf8',
    )
    const commentSource = readFileSync(
      join(srcDir, 'features/workitem/components/CommentThread.vue'),
      'utf8',
    )

    expect(switcherSource).toMatch(/\.proj-palette__input:focus-visible\s*\{[\s\S]*?box-shadow:\s*none;/)
    expect(switcherSource).toContain('.proj-palette__search:focus-within')
    expect(commentSource).toMatch(/\.comment-composer__input:focus-visible\s*\{[\s\S]*?box-shadow:\s*none;/)
    expect(commentSource).toContain('box-shadow: var(--focus-ring);')
  })

  it('AiAutomationPoolView 与 HomeView 的 .v3-select 不再残留原生外框样式且显式声明紧凑宽度', () => {
    const files = [
      'features/ai/AiAutomationPoolView.vue',
      'features/home/HomeView.vue',
    ]

    for (const rel of files) {
      const source = readFileSync(join(srcDir, rel), 'utf8')
      const baseBlockMatch = source.match(/\.v3-select\s*\{([^}]*)\}/)
      expect(baseBlockMatch, `${rel} 应定义 .v3-select 规则`).not.toBeNull()
      const block = baseBlockMatch![1]
      expect(block, `${rel} 的 .v3-select 不应再设置外层 padding`).not.toMatch(/\bpadding\s*:/)
      expect(block, `${rel} 的 .v3-select 不应再设置外层 box-shadow`).not.toMatch(/\bbox-shadow\s*:/)
      expect(block, `${rel} 的 .v3-select 应声明 --el-select-width`).toMatch(/--el-select-width\s*:/)
      expect(block, `${rel} 的 .v3-select 应使用 width: var(--el-select-width)`).toMatch(
        /width\s*:\s*var\(--el-select-width\)/,
      )
      expect(source, `${rel} 不应保留原生 .v3-select:focus 外框样式`).not.toMatch(
        /\.v3-select:focus\s*\{/,
      )
    }
  })
})
