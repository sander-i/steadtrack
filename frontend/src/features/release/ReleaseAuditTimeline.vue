<script setup lang="ts">
import { computed } from 'vue'
import type {
  JointIterationEventResponse,
  ReleaseSnapshotResponse,
} from '@/api/releases'
import CopyableCode from './CopyableCode.vue'
import {
  formatBranchShortName,
  formatReleaseDateTime,
  releaseEventText,
  rollbackModeText,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    snapshot?: ReleaseSnapshotResponse | null
    events: ReadonlyArray<JointIterationEventResponse>
  }>(),
  {
    snapshot: null,
  },
)

const orderedEvents = computed<JointIterationEventResponse[]>(() =>
  [...props.events].sort((left, right) => right.seq - left.seq),
)
</script>

<template>
  <div class="audit-grid" data-test="release-audit-section">
    <section v-if="snapshot" class="panel-card" data-test="release-snapshot-card">
      <header class="panel-card__head">
        <div>
          <h3 class="panel-card__title">不可变发布快照</h3>
          <p class="panel-card__sub">
            冻结版本 r{{ snapshot.frozenRevision }} · 记录发布提交、树哈希断言与整体回滚依据
          </p>
        </div>
        <el-tag
          size="small"
          :type="snapshot.rolledBack ? 'info' : 'success'"
          data-test="snapshot-status-tag"
        >
          {{ snapshot.rolledBack ? '已整体回滚' : '已原子发布' }}
        </el-tag>
      </header>

      <div class="panel-card__body">
        <dl class="snapshot-kv">
          <div class="snapshot-kv__item">
            <dt>发布标签（releaseTag）</dt>
            <dd>
              <CopyableCode
                :text="snapshot.releaseTag"
                code-data-test="snapshot-release-tag"
                truncate
              />
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>发布提交 SHA</dt>
            <dd>
              <CopyableCode
                :text="shortSha(snapshot.releaseCommitSha, 10)"
                :copy-value="snapshot.releaseCommitSha"
                :title="snapshot.releaseCommitSha"
                code-data-test="snapshot-commit-sha"
              />
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>已验证 Tree SHA</dt>
            <dd>
              <CopyableCode
                :text="shortSha(snapshot.verifiedTreeSha, 10)"
                :copy-value="snapshot.verifiedTreeSha"
                :title="snapshot.verifiedTreeSha"
              />
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>不可变制品</dt>
            <dd>
              <CopyableCode
                v-if="snapshot.releaseArtifactRef"
                :text="snapshot.releaseArtifactRef"
                code-data-test="snapshot-artifact-ref"
                truncate
              />
              <span v-else class="muted">—</span>
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>目标分支 &amp; 发布前基线</dt>
            <dd>
              {{ formatBranchShortName(snapshot.baseRef) }} ·
              <code :title="snapshot.baseShaBeforeRelease">
                {{ shortSha(snapshot.baseShaBeforeRelease) }}
              </code>
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>支持回滚模式</dt>
            <dd>
              <el-tag
                size="small"
                :type="snapshot.rollbackMode === 'FORWARD_FIX_ONLY' ? 'danger' : 'warning'"
              >
                {{ rollbackModeText(snapshot.rollbackMode) }}
              </el-tag>
            </dd>
          </div>
          <div class="snapshot-kv__item">
            <dt>发布人 / 发布时间</dt>
            <dd>
              {{ snapshot.publishedBy || '—' }} · {{ formatReleaseDateTime(snapshot.publishedAt) }}
            </dd>
          </div>
          <div v-if="snapshot.rolledBack" class="snapshot-kv__item snapshot-kv__item--wide">
            <dt>回滚记录</dt>
            <dd data-test="snapshot-rollback-info">
              回滚人：{{ snapshot.rolledBackBy || '—' }} ·
              时间：{{ formatReleaseDateTime(snapshot.rolledBackAt) }}
              <template v-if="snapshot.rollbackTag">
                · 回滚标签 <code>{{ snapshot.rollbackTag }}</code>
              </template>
              <template v-if="snapshot.rollbackCommitSha">
                · 提交 <code :title="snapshot.rollbackCommitSha">{{ shortSha(snapshot.rollbackCommitSha) }}</code>
              </template>
              <div v-if="snapshot.rollbackReason" class="rollback-reason">
                回滚原因：{{ snapshot.rollbackReason }}
              </div>
            </dd>
          </div>
        </dl>
      </div>
    </section>

    <section class="panel-card" data-test="release-timeline-card">
      <header class="panel-card__head">
        <div>
          <h3 class="panel-card__title">全链路审计时间线（{{ orderedEvents.length }}）</h3>
          <p class="panel-card__sub">
            完整留存每次清单版本演进、预检结果、冲突决策、高风险复核、发布队列推进与整体回滚记录。
          </p>
        </div>
      </header>

      <div class="panel-card__body">
        <el-empty
          v-if="orderedEvents.length === 0"
          description="暂无审计事件记录"
          data-test="release-timeline-empty"
        />
        <ul v-else class="timeline-list" data-test="release-timeline-list">
          <li
            v-for="ev in orderedEvents"
            :key="ev.id || ev.seq"
            class="timeline-item"
            data-test="release-timeline-event"
            :data-event-type="ev.eventType"
            :data-seq="ev.seq"
          >
            <div class="timeline-item__head">
              <span class="timeline-item__seq">#{{ ev.seq }}</span>
              <strong class="timeline-item__type">{{ releaseEventText(ev.eventType) }}</strong>
              <el-tag v-if="ev.revision !== null" size="small" type="info">
                r{{ ev.revision }}
              </el-tag>
              <span class="timeline-item__actor">{{ ev.actorName || ev.actorId || '系统编排器' }}</span>
              <span class="timeline-item__time">{{ formatReleaseDateTime(ev.createdAt) }}</span>
            </div>
            <div v-if="ev.message" class="timeline-item__msg">{{ ev.message }}</div>
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>

<style scoped>
.audit-grid {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.panel-card {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.panel-card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--v3-line);
  flex-wrap: wrap;
}

.panel-card__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.panel-card__sub {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.panel-card__body {
  padding: 16px 18px;
}

.snapshot-kv {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 20px;
}

.snapshot-kv__item--wide {
  grid-column: 1 / -1;
}

.snapshot-kv__item dt {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  margin-bottom: 4px;
}

.snapshot-kv__item dd {
  margin: 0;
  font-size: 13px;
}

.panel-card code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.muted {
  color: var(--v3-ink-3, #69635a);
}

.rollback-reason {
  margin-top: 6px;
  color: var(--v3-err, #b83521);
}

.timeline-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.timeline-item {
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px solid var(--v3-line);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.timeline-item__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.timeline-item__seq {
  font-family: var(--font-mono, monospace);
  color: var(--v3-ink-3, #69635a);
}

.timeline-item__type {
  font-size: 13px;
  color: var(--v3-ink, #1f1b16);
}

.timeline-item__actor {
  color: var(--v3-ink-2, #544e44);
}

.timeline-item__time {
  margin-left: auto;
  color: var(--v3-ink-3, #69635a);
}

.timeline-item__msg {
  font-size: 13px;
  color: var(--v3-ink-2, #544e44);
  line-height: 20px;
}

@media (max-width: 768px) {
  .snapshot-kv {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
