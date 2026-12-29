<script lang="ts">
/**
 * 负责人变更二次确认（纯函数，供单测）。
 *
 * 后端 `ProjectService.syncOwnerRoles` 会把新负责人提升为 OWNER，并把原负责人
 * （若其角色为 OWNER）降为 MEMBER。该副作用不可在页面上撤销，提交前必须讲清。
 */
export interface OwnerChangeConfirmation {
  title: string
  message: string
}

export interface OwnerChangeInput {
  previousOwnerId: string
  previousOwnerName: string
  nextOwnerId: string
  nextOwnerName: string
}

export function buildOwnerChangeConfirmation(
  input: OwnerChangeInput,
): OwnerChangeConfirmation | null {
  const { previousOwnerId, previousOwnerName, nextOwnerId, nextOwnerName } = input
  if (!previousOwnerId || !nextOwnerId || previousOwnerId === nextOwnerId) {
    return null
  }
  const next = nextOwnerName.trim() || nextOwnerId
  const previous = previousOwnerName.trim() || previousOwnerId
  return {
    title: '变更项目负责人？',
    message: `将由「${next}」接任项目负责人，原负责人「${previous}」将降为普通成员并失去成员 / 状态 / 迭代管理权限。确定继续？`,
  }
}
</script>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import { archiveProject, listMembers, updateProject } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { isArchivedProject } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'

/**
 * 项目设置 · 基本信息（FR-PROJ-02 / 04）。
 * 归档后整个项目只读，保存与归档入口均禁用。
 */
const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()

const formRef = ref<FormInstance>()
const form = reactive({
  name: '',
  description: '',
  ownerId: '',
  bugVerificationFourEyes: true,
})

const isReadOnly = computed(() => isArchivedProject(project.value))

const rules: FormRules = {
  name: [
    { required: true, message: '请输入项目名称', trigger: 'blur' },
    { max: 128, message: '项目名称最多 128 个字符', trigger: 'blur' },
  ],
  ownerId: [{ required: true, message: '请选择项目负责人', trigger: 'change' }],
}

watch(
  project,
  (value) => {
    if (!value) {
      return
    }
    form.name = value.name
    form.description = value.description ?? ''
    form.ownerId = value.ownerId
    form.bugVerificationFourEyes = value.bugVerificationFourEyes !== false
  },
  { immediate: true },
)

const { data: membersData } = useQuery({
  queryKey: computed(() => qk.members(projectKey.value)),
  queryFn: () => listMembers(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

interface OwnerOption {
  userId: string
  label: string
}

const ownerOptions = computed<OwnerOption[]>(() => {
  const options: OwnerOption[] = (membersData.value ?? []).map((member) => ({
    userId: member.userId,
    label: `${member.displayName}（${member.username}）`,
  }))
  const current = project.value
  if (current && !options.some((option) => option.userId === current.ownerId)) {
    options.unshift({
      userId: current.ownerId,
      label: `${current.ownerName}（当前负责人）`,
    })
  }
  return options
})

function memberDisplayName(userId: string): string {
  const member = (membersData.value ?? []).find((entry) => entry.userId === userId)
  return member?.displayName || member?.username || ''
}

/** 负责人展示名：优先当前项目详情的 ownerName，其次成员列表，最后退回用户 ID。 */
function ownerDisplayName(userId: string): string {
  const current = project.value
  if (current && current.ownerId === userId && current.ownerName) {
    return current.ownerName
  }
  return memberDisplayName(userId) || userId
}

function invalidateProjectSurfaces(): void {
  const key = projectKey.value
  if (!key) {
    return
  }
  void queryClient.invalidateQueries({ queryKey: qk.project(key) })
  void queryClient.invalidateQueries({ queryKey: qk.projects() })
  void queryClient.invalidateQueries({ queryKey: qk.members(key) })
  void queryClient.invalidateQueries({ queryKey: qk.projectRole(key) })
}

const updateMutation = useMutation({
  mutationFn: () =>
    updateProject(projectKey.value, {
      name: form.name.trim(),
      description: form.description.trim(),
      ownerId: form.ownerId,
      bugVerificationFourEyes: form.bugVerificationFourEyes,
    }),
  onSuccess: () => {
    ElMessage.success('项目信息已保存')
    invalidateProjectSurfaces()
  },
})

async function submitBasic(): Promise<void> {
  if (isReadOnly.value) {
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  const current = project.value
  if (current) {
    const confirmation = buildOwnerChangeConfirmation({
      previousOwnerId: current.ownerId,
      previousOwnerName: ownerDisplayName(current.ownerId),
      nextOwnerId: form.ownerId,
      nextOwnerName: ownerDisplayName(form.ownerId),
    })
    if (confirmation) {
      try {
        await ElMessageBox.confirm(confirmation.message, confirmation.title, {
          type: 'warning',
          confirmButtonText: '确认变更',
          cancelButtonText: '取消',
        })
      } catch {
        // 取消：不提交，下拉回滚到原负责人。
        form.ownerId = current.ownerId
        return
      }
    }
  }
  updateMutation.mutate()
}

const archiveMutation = useMutation({
  mutationFn: () => archiveProject(projectKey.value),
  onSuccess: () => {
    ElMessage.success('项目已归档，当前为只读状态')
    invalidateProjectSurfaces()
  },
})

async function confirmArchive(): Promise<void> {
  const current = project.value
  if (!current || isReadOnly.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `归档「${current.name}」后项目变为只读：不能修改基本信息、成员与状态配置，也不再出现在默认项目列表；数据仍可查询与导出。`,
      '归档项目？',
      {
        type: 'warning',
        confirmButtonText: '归档项目',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  archiveMutation.mutate()
}
</script>

<template>
  <div class="settings-grid">
    <section class="panel">
      <div class="panel__head">
        <div>
          <div class="panel__title">项目信息</div>
          <div class="panel__sub">项目 key 创建后不可修改，工作项编号前缀依赖此值</div>
        </div>
        <el-button
          type="primary"
          :loading="updateMutation.isPending.value"
          :disabled="isReadOnly || !project"
          @click="submitBasic"
        >
          保存
        </el-button>
      </div>

      <div class="panel__body">
        <el-alert
          v-if="isReadOnly"
          class="mb-4"
          type="info"
          show-icon
          :closable="false"
          title="项目已归档，当前为只读状态"
          description="归档项目仍可查询与导出，但不能修改基本信息、成员或状态配置。"
        />

        <el-form ref="formRef" :model="form" :rules="rules" label-position="top">
          <div class="form-grid">
            <el-form-item label="项目 key">
              <el-input :model-value="project?.key ?? ''" disabled>
                <template #suffix>
                  <span class="i-carbon-locked text-[13px] text-[var(--n-400)]" />
                </template>
              </el-input>
              <div class="form-hint">2–10 位大写字母，全局唯一，创建后不可修改。</div>
            </el-form-item>

            <el-form-item label="项目负责人" prop="ownerId">
              <el-select
                v-model="form.ownerId"
                filterable
                no-match-text="无匹配项"
                style="width: 100%"
                :disabled="isReadOnly"
              >
                <el-option
                  v-for="option in ownerOptions"
                  :key="option.userId"
                  :label="option.label"
                  :value="option.userId"
                />
              </el-select>
            </el-form-item>
          </div>

          <el-form-item label="项目名称" prop="name">
            <el-input
              v-model="form.name"
              maxlength="128"
              show-word-limit
              :disabled="isReadOnly"
            />
          </el-form-item>

          <el-form-item label="描述">
            <el-input
              v-model="form.description"
              type="textarea"
              :rows="4"
              placeholder="一句话说明项目目标与范围"
              :disabled="isReadOnly"
            />
          </el-form-item>

          <el-form-item label="BUG 验收四眼原则">
            <div class="verification-policy">
              <el-switch
                v-model="form.bugVerificationFourEyes"
                :disabled="isReadOnly"
                active-text="禁止修复人自验"
                inactive-text="允许自验"
              />
              <div class="form-hint">
                开启时，BUG 的当前负责人不能提交验收结论；需要项目其他成员验证。平台管理员仍可代验。
              </div>
            </div>
          </el-form-item>
        </el-form>
      </div>
    </section>

    <aside class="side-stack">
      <section class="panel">
        <div class="panel__head">
          <div>
            <div class="panel__title">危险操作</div>
            <div class="panel__sub">影响所有项目成员，请确认后执行</div>
          </div>
        </div>
        <div class="panel__body">
          <template v-if="isReadOnly">
            <div class="danger-hint">
              该项目已归档。归档不可通过前端撤销；如需恢复，请联系系统管理员。
            </div>
            <el-button type="danger" plain style="width: 100%" disabled>
              已归档
            </el-button>
          </template>
          <template v-else>
            <div class="danger-hint">
              归档后项目变为<b>只读</b>：不可新建或编辑工作项，不出现在默认项目列表，
              但数据仍可查询与导出。归档操作不可通过前端撤销。
            </div>
            <el-button
              type="danger"
              plain
              style="width: 100%"
              :loading="archiveMutation.isPending.value"
              @click="confirmArchive"
            >
              归档项目
            </el-button>
          </template>
        </div>
      </section>

      <section class="panel">
        <div class="panel__head">
          <div class="panel__title">项目状态</div>
        </div>
        <div class="panel__body status-body">
          <el-tag :type="isReadOnly ? 'info' : 'success'" effect="plain" size="small">
            {{ isReadOnly ? '已归档' : '进行中' }}
          </el-tag>
          <span class="status-body__hint">
            {{ isReadOnly ? '只读，仍可查询与导出' : '可正常编辑项目与协作' }}
          </span>
        </div>
      </section>
    </aside>
  </div>
</template>

<style scoped>
.settings-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  gap: 14px;
  align-items: start;
}

.side-stack {
  display: grid;
  gap: 14px;
}

.panel {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--n-100);
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
}

.panel__body {
  padding: 18px;
}

.form-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 0 16px;
}

.form-hint {
  margin-top: 5px;
  font-size: 12px;
  line-height: 17px;
  color: var(--n-500);
}

.danger-hint {
  margin-bottom: 12px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-600);
}

.danger-hint b {
  color: var(--danger-text);
}

.status-body {
  display: flex;
  align-items: center;
  gap: 10px;
}

.status-body__hint {
  font-size: 12px;
  color: var(--n-500);
}

@media (max-width: 1100px) {
  .settings-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .form-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
