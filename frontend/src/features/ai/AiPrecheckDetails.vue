<script setup lang="ts">
import { computed } from 'vue'
import {
  AI_PRECHECK_RESULT_LABELS,
  precheckBlockingChecks,
  type AiPrecheckResultRecord,
} from '@/api/ai'
import {
  formatAiDateTime,
  precheckResultText,
  precheckResultTone,
} from '@/features/ai/aiFormat'

/**
 * AI 预检结果展示（STEADTRACK-31）。
 *
 * 复用位置：详情页操作区（最近一次预检）与触发确认弹窗（本次预检）。
 * 阻断时逐条展示 checks 原因，不只显示汇总状态。
 */
const props = withDefaults(
  defineProps<{
    precheck: AiPrecheckResultRecord | null
    /** 紧凑模式：弹窗内使用，减少上下留白。 */
    compact?: boolean
  }>(),
  { compact: false },
)

const checks = computed(() => props.precheck?.checks ?? [])
const blockCount = computed(() => precheckBlockingChecks(props.precheck).length)
const resultText = computed(() => precheckResultText(props.precheck))
const resultTone = computed(() => precheckResultTone(props.precheck))
const summaryText = computed(() => {
  const precheck = props.precheck
  if (!precheck) {
    return '尚未预检'
  }
  if (precheck.stale) {
    return `预检结果已失效（${AI_PRECHECK_RESULT_LABELS[precheck.result]}），需要重新预检`
  }
  if (precheck.result === 'BLOCK') {
    return `预检阻断：共 ${blockCount.value} 条阻断原因`
  }
  return '预检通过，可以触发 AI 自动化'
})
</script>

<template>
  <div
    class="precheck"
    :class="{ 'precheck--compact': compact }"
    data-test="ai-precheck-details"
  >
    <div class="precheck__head">
      <div class="precheck__title-row">
        <span class="precheck__title">预检状态</span>
        <el-tag
          size="small"
          :type="resultTone"
          :disable-transitions="true"
          data-test="ai-precheck-status"
        >
          {{ resultText }}
        </el-tag>
      </div>
      <div v-if="precheck" class="precheck__meta">
        <span v-if="precheck.ruleVersion">规则版本：{{ precheck.ruleVersion }}</span>
        <span v-if="precheck.createdAt">预检时间：{{ formatAiDateTime(precheck.createdAt) }}</span>
        <span v-if="precheck.changeCategory">改动类别：{{ precheck.changeCategory }}</span>
      </div>
    </div>

    <p class="precheck__summary" data-test="ai-precheck-summary">{{ summaryText }}</p>

    <ul v-if="checks.length > 0" class="precheck__checks" data-test="ai-precheck-checks">
      <li
        v-for="(check, index) in checks"
        :key="`${check.ruleKey}-${index}`"
        class="precheck__check"
        :class="check.status === 'BLOCK' ? 'precheck__check--block' : 'precheck__check--pass'"
        :data-status="check.status"
        data-test="ai-precheck-check"
      >
        <span class="precheck__check-status">
          {{ check.status === 'BLOCK' ? '阻断' : '通过' }}
        </span>
        <span class="precheck__check-message">{{ check.message }}</span>
        <span v-if="check.ruleKey" class="precheck__check-key">{{ check.ruleKey }}</span>
      </li>
    </ul>

    <div
      v-if="precheck && precheck.stale"
      class="precheck__stale"
      data-test="ai-precheck-stale"
    >
      工作项内容或配置在预检后发生变更，该预检结果已失效；触发前会自动重新预检。
    </div>
  </div>
</template>

<style scoped>
.precheck {
  padding: 14px 16px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.precheck--compact {
  padding: 12px 14px;
}

.precheck__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.precheck__title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.precheck__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.precheck__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  font-size: 11.5px;
  color: var(--n-500);
}

.precheck__summary {
  margin: 8px 0 0;
  font-size: 12.5px;
  line-height: 19px;
  color: var(--n-700);
}

.precheck__checks {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.precheck__check {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 6px 9px;
  font-size: 12px;
  line-height: 18px;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
}

.precheck__check--pass {
  color: var(--n-700);
  background: var(--n-0);
  border-color: var(--n-200);
}

.precheck__check--block {
  color: var(--danger-text);
  background: var(--danger-bg);
  border-color: var(--danger-bd);
}

.precheck__check-status {
  flex: none;
  font-weight: 600;
}

.precheck__check-message {
  flex: 1;
  min-width: 0;
  word-break: break-word;
}

.precheck__check-key {
  flex: none;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  color: var(--n-400);
}

.precheck__stale {
  margin-top: 8px;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--warning-text);
}
</style>
