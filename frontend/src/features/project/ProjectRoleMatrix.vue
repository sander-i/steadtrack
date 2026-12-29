<script setup lang="ts">
import {
  PROJECT_ROLE_COLUMNS,
  ROLE_CAPABILITY_ROWS,
  roleAllows,
} from '@/features/project/projectPermissions'
</script>

<template>
  <section class="panel">
    <div class="panel__head">
      <div>
        <div class="panel__title">角色能力矩阵</div>
        <div class="panel__sub">来自需求文档 §5，只读展示 · 前端仅用于入口显隐，最终由后端判定</div>
      </div>
    </div>

    <div class="matrix-wrap">
      <table class="role-matrix">
        <thead>
          <tr>
            <th class="role-matrix__cap">能力</th>
            <th v-for="column in PROJECT_ROLE_COLUMNS" :key="column.role">
              {{ column.label }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in ROLE_CAPABILITY_ROWS" :key="row.permission">
            <td class="role-matrix__cap">{{ row.label }}</td>
            <td v-for="column in PROJECT_ROLE_COLUMNS" :key="column.role">
              <span
                v-if="roleAllows(column.role, row.permission)"
                class="role-matrix__yes"
                :aria-label="`${column.label} 具备${row.label}能力`"
              >
                ✓
              </span>
              <span
                v-else
                class="role-matrix__no"
                :aria-label="`${column.label} 不具备${row.label}能力`"
              >
                —
              </span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <p class="matrix-note">
      系统管理员是全局标记，在项目内短路为管理员；项目负责人、成员、只读均为项目级角色，
      同一用户在不同项目可以有不同角色。
    </p>
  </section>
</template>

<style scoped>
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

.matrix-wrap {
  padding: 4px 18px 0;
  overflow-x: auto;
}

.role-matrix {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.role-matrix th,
.role-matrix td {
  padding: 10px 12px;
  border-bottom: 1px solid var(--n-100);
  text-align: center;
  white-space: nowrap;
}

@media (max-height: 850px) {
  .panel__head {
    padding: 12px 18px;
  }

  .role-matrix th,
  .role-matrix td {
    padding: 7px 12px;
  }

  .matrix-note {
    padding-top: 8px;
    padding-bottom: 8px;
  }
}

.role-matrix th {
  font-size: 12px;
  font-weight: 500;
  color: var(--n-500);
  background: var(--n-25);
}

.role-matrix th:first-child,
.role-matrix td:first-child {
  text-align: left;
}

.role-matrix tbody tr:hover {
  background: var(--n-25);
}

.role-matrix__cap {
  color: var(--n-700);
}

.role-matrix__yes {
  display: inline-grid;
  place-items: center;
  width: 20px;
  height: 20px;
  color: var(--success-text);
  background: var(--success-bg);
  border: 1px solid var(--success-bd);
  border-radius: 50%;
  font-size: 11px;
  font-weight: 700;
}

.role-matrix__no {
  color: var(--n-300);
}

.matrix-note {
  margin: 14px 18px 16px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}
</style>
