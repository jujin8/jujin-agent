<template>
  <NCard size="small" title="设置">
    <NSpace vertical :size="16" style="max-width:480px">
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">默认市场</label>
        <NSelect :value="uiStore.defaultMarket" :options="mktOptions" size="small" @update:value="uiStore.setDefaultMarket" />
      </div>
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">默认诊股模式</label>
        <NSelect :value="uiStore.defaultDiagMode" :options="diagModeOptions" size="small" @update:value="uiStore.setDefaultDiagMode" />
      </div>
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">投资风格</label>
        <NSelect :value="uiStore.defaultInvestStyle" :options="investStyleOptions" size="small" @update:value="uiStore.setDefaultInvestStyle" />
      </div>
    </NSpace>
  </NCard>

  <NCard size="small" title="API 密钥" style="margin-top:16px" class="api-keys">
    <NAlert v-if="loadError" type="error" :bordered="false">{{ loadError }}</NAlert>
    <NAlert v-else type="info" :bordered="false" class="keys-note">
      保存写入 <code>{{ keyStatus?.configPath || 'config.json' }}</code>，<b>重启后端后生效</b>；
      完整密钥不会回显，只显示掩码与生效来源。系统属性 / 环境变量优先于配置文件，
      若来源不是 config.json，改文件不会覆盖它。
    </NAlert>

    <div v-for="f in keyStatus?.fields || []" :key="f.key" class="key-row">
      <div class="key-head">
        <span class="key-label">{{ f.label }}</span>
        <NTag size="tiny" :bordered="false" :type="f.configured ? 'success' : 'default'">
          {{ f.configured ? '已配置' : '未配置' }}
        </NTag>
        <span v-if="f.configured" class="key-source">{{ f.source }}</span>
        <span v-if="f.configured" class="key-masked">{{ f.masked }}</span>
      </div>
      <div class="key-usage">{{ f.usage }} · 影响：{{ f.requiredFor }}</div>
      <div class="key-input-row">
        <NInput v-model:value="drafts[f.key]" type="password" show-password-on="click"
          size="small" :placeholder="f.configured ? '输入新值（留空不修改）' : '粘贴密钥'" />
        <NButton size="small" type="primary" :disabled="busy || !drafts[f.key]"
          :loading="saving === f.key" @click="saveKey(f.key)">保存</NButton>
        <NButton size="small" quaternary :disabled="busy || !f.configured"
          :loading="clearing === f.key" @click="clearKey(f.key)">清除</NButton>
      </div>
      <div class="key-hint">{{ f.hint }}</div>
    </div>
  </NCard>

  <div style="margin-top:16px">
    <SiteRecipes />
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { NAlert, NButton, NCard, NInput, NSpace, NSelect, NTag, useMessage } from 'naive-ui'
import { useUiStore } from '../stores/ui'
import { api } from '../api/client'
import type { SettingKeys, SettingKeysSaved } from '../api/generated'
import SiteRecipes from '../components/SiteRecipes.vue'

const uiStore = useUiStore()
const message = useMessage()

const mktOptions = [
  { label: 'A股', value: 'CN' },
  { label: '美股', value: 'US' },
  { label: '港股', value: 'HK' },
]
const diagModeOptions = [
  { label: '深度诊股', value: 'full' },
  { label: '快速诊股', value: 'light' },
]
const investStyleOptions = [
  { label: '价值投资', value: 'value' },
  { label: '趋势投资', value: 'momentum' },
  { label: '成长投资(GARP)', value: 'garp' },
  { label: '量化策略', value: 'quant' },
]

const keyStatus = ref<SettingKeys | null>(null)
const drafts = reactive<Record<string, string>>({})
const loadError = ref('')
const saving = ref('')
const clearing = ref('')
const busy = ref(false)

function apply(saved: SettingKeysSaved): void {
  keyStatus.value = {
    configPath: saved.configPath,
    restartRequired: saved.restartRequired,
    fields: saved.fields,
  }
}

async function loadKeys(): Promise<void> {
  try {
    const data = await api.get<SettingKeys>('/api/settings/keys')
    keyStatus.value = data
    for (const f of data.fields || []) {
      if (!(f.key in drafts)) drafts[f.key] = ''
    }
  } catch (e: any) {
    loadError.value = '读取密钥配置失败：' + (e?.message || '网络错误')
  }
}

async function saveKey(key: string): Promise<void> {
  const value = (drafts[key] || '').trim()
  if (!value) return
  saving.value = key
  busy.value = true
  try {
    const saved = await api.put<SettingKeysSaved>('/api/settings/keys', { values: { [key]: value } })
    apply(saved)
    drafts[key] = ''
    message.success('已保存，重启后端后生效')
  } catch (e: any) {
    message.error('保存失败：' + (e?.message || '网络错误'))
  } finally {
    saving.value = ''
    busy.value = false
  }
}

async function clearKey(key: string): Promise<void> {
  clearing.value = key
  busy.value = true
  try {
    const saved = await api.put<SettingKeysSaved>('/api/settings/keys', { clear: [key] })
    apply(saved)
    message.success('已清除；若环境变量仍提供该值，会继续生效')
  } catch (e: any) {
    message.error('清除失败：' + (e?.message || '网络错误'))
  } finally {
    clearing.value = ''
    busy.value = false
  }
}

onMounted(loadKeys)
</script>

<style scoped>
.api-keys {
  max-width: 720px;
}
.keys-note {
  margin-bottom: 12px;
}
.key-row {
  padding: 10px 0;
  border-top: 1px solid var(--n-border-color, #eee);
}
.key-row:first-of-type {
  border-top: none;
  padding-top: 0;
}
.key-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.key-label {
  font-weight: 600;
  font-size: 13px;
}
.key-source,
.key-masked {
  font-size: 12px;
  color: var(--n-text-color-3, #888);
}
.key-masked {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.key-usage,
.key-hint {
  font-size: 12px;
  color: var(--n-text-color-3, #888);
  margin-top: 2px;
}
.key-input-row {
  display: flex;
  gap: 8px;
  margin-top: 6px;
  align-items: center;
}
.key-input-row .n-input {
  flex: 1;
}
</style>
