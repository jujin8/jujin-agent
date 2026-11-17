<template>
  <div class="agent-view">
    <NCard size="small" title="Agent 角色面">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <span class="role-count">{{ roles.length }} 个角色</span>
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
        </NSpace>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ error }}
      </NAlert>

      <NSpin :show="loading">
        <div class="role-grid">
          <NCard v-for="role in roles" :key="role.id" size="small" class="role-card">
            <div class="role-head">
              <NTag size="small" :type="tagType(role.kind)">{{ kindLabel(role.kind) }}</NTag>
              <code>{{ role.id }}</code>
            </div>
            <h3>{{ role.label }}</h3>
            <div class="role-access">
              <span>{{ marketLabel(role.markets) }}</span>
              <span>{{ accessLabel(role.agentAccess) }}</span>
            </div>
            <p class="identity">{{ role.identity }}</p>
            <p class="responsibility">{{ role.responsibility }}</p>
          </NCard>
        </div>
        <div v-if="!loading && !error && roles.length === 0" class="empty">
          暂无角色目录数据。
        </div>
      </NSpin>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NAlert, NButton, NCard, NSpin, NSpace, NTag } from 'naive-ui'

interface RoleView {
  id: string
  label: string
  responsibility: string
  identity: string
  markets: string[]
  agentAccess: string
  kind: string
}

const roles = ref<RoleView[]>([])
const loading = ref(false)
const error = ref('')

const kindLabels: Record<string, string> = {
  analyst: '分析师',
  manager: '研究经理',
  planner: '计划',
  executor: '交易执行',
  debater: '辩论席',
  reviewer: '审阅',
  risk: '风险',
  decider: '决策',
}

const kindTypes: Record<string, 'default' | 'info' | 'success' | 'warning' | 'error'> = {
  analyst: 'info',
  manager: 'success',
  planner: 'default',
  executor: 'default',
  debater: 'warning',
  reviewer: 'default',
  risk: 'error',
  decider: 'success',
}

function kindLabel(kind: string) {
  return kindLabels[kind] || kind
}

function marketLabel(markets: string[]) {
  if (!markets || markets.length === 0) return '市场未知'
  if (markets.length >= 3) return '全市场'
  return markets.map((m) => ({ CN: 'A股', US: '美股', HK: '港股' } as any)[m] || m).join(' / ')
}

function accessLabel(access: string) {
  return access === 'consult' ? 'Agent 可咨询' : '仅 DAG'
}

function tagType(kind: string) {
  return kindTypes[kind] || 'default'
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const response = await fetch('/api/roles')
    if (!response.ok) throw new Error(`HTTP ${response.status}`)
    const data = await response.json()
    roles.value = Array.isArray(data.roles) ? data.roles : []
  } catch (e: any) {
    error.value = '角色目录加载失败：' + (e?.message || '未知错误')
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.agent-view {
  height: 100%;
  overflow-y: auto;
  padding: 8px;
}
.role-count {
  font-size: 12px;
  opacity: 0.65;
}
.role-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 10px;
}
.role-card h3 {
  margin: 10px 0 6px;
  font-size: 16px;
}
.role-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.role-head code {
  font-size: 11px;
  opacity: 0.55;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.role-access {
  display: flex;
  gap: 8px;
  margin-top: 6px;
  font-size: 11px;
  opacity: 0.62;
}
.identity {
  margin: 8px 0 8px;
  font-size: 13px;
  line-height: 1.5;
  opacity: 0.85;
}
.responsibility {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  opacity: 0.65;
}
.empty {
  padding: 40px 0;
  text-align: center;
  opacity: 0.55;
}
</style>
