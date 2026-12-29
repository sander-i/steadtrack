<script setup lang="ts">
import { computed } from 'vue'

/**
 * 统计口径说明区（FR-STAT-03 / UI 说明 §8）。
 * 8 条固定口径 + 1 条工时统计说明（STEADTRACK-25）+ calcVersion；加载中版本显示「—」。
 */
const props = defineProps<{
  calcVersion: number | null
}>()

const versionLabel = computed(() =>
  props.calcVersion === null ? '—' : String(props.calcVersion),
)
</script>

<template>
  <section class="method-note" aria-label="统计口径说明">
    <div class="method-note__head">
      <span class="i-carbon-information-filled text-[15px] text-[var(--n-500)]" />
      统计口径说明
      <span class="method-note__ver">
        口径版本 v{{ versionLabel }}（calc_version={{ versionLabel }}）· 2026-12-06 评审定稿
      </span>
    </div>

    <div class="method-note__body">
      <div class="method-note__grid">
        <div class="method-item">
          <span class="method-item__n">1</span>
          <div>
            <b>时间与切月</b>：所有时间以 <code>Asia/Shanghai</code>
            存储与切分；月末最后一天 23:30 完成的工作项计入当月，不计入次月（FR-STAT-07）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">2</span>
          <div>
            <b>完成数归属</b>：按完成时间归属月份，不按创建月份；跨月任务计入完成当月（FR-STAT-01）。月度完成数按
            <b>完成次数</b>计，重开再完成计两次。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">3</span>
          <div>
            <b>完成率</b>：<code>完成率 = 当期去重完成工作项数 ÷（期初未完成 + 当期新增）</code>，上限
            100%；期初未完成取上月最后一日未完成数。分子按工作项去重，与「完成次数」不同（FR-STAT-03）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">4</span>
          <div>
            <b>重开</b>：<code>done → doing</code>
            计为一次重开；重开后再完成，完成次数计两次、完成率分子仍只计一项；平均周期以
            <b>最终完成</b>时间为准（FR-STAT-04 / 05）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">5</span>
          <div>
            <b>逾期</b>：<code>逾期 = 未完成且 due_date &lt; 今天</code>
            ；已完成与已取消不计入；<code>逾期率 = 逾期数 ÷ 当前未完成数</code>，分母为 0 时显示
            <code>—</code>。逾期是<b>当前时点快照</b>，不随月份变化（FR-STAT-06）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">6</span>
          <div>
            <b>平均周期与中位数</b>：按类型取「创建 → 最终完成」时长的<b>中位数</b>；中位数
            <b>不可由日均值再聚合</b>，需基于逐条样本计算，避免长尾任务拉高（FR-STAT-04）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">7</span>
          <div>
            <b>软删除与归档</b>：<b>软删除保留删除前历史</b>——删除日之前的月份数字不变，删除日起不再计入新增/未完成/逾期；<b>归档项目不参与夜间重建</b>，统计冻结在归档前（FR-ITEM-07）。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">8</span>
          <div>
            <b>数据来源</b>：由 <code>work_item_event</code> 重建
            <code>fact_state_interval</code> 与 <code>stat_daily</code>，报表读取快照；口径变更需版本化，历史报表按当时口径保留。
          </div>
        </div>
        <div class="method-item">
          <span class="method-item__n">9</span>
          <div>
            <b>工时统计</b>：工时分析直接实时汇总 <code>worklog</code>，按
            <code>work_date</code> 归属自然年，不依赖 <code>stat_daily</code> 重建；预估偏差
            <code>= 实际工时 - 已登记工时工作项的预估之和</code>，无已估工作项时不显示偏差（STEADTRACK-25）。
          </div>
        </div>
      </div>
    </div>

    <div class="method-note__foot">
      <span class="i-carbon-locked text-[13px] text-[var(--n-400)]" />
      口径变更需版本化，历史报表按当时口径保留。
      <span style="margin-left: auto">CSV 导出的文件头会写入口径说明行（FR-EXPORT-01）。</span>
    </div>
  </section>
</template>