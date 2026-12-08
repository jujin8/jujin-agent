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

  <NCard size="small" title="API 密钥与 LLM 配置" style="margin-top:16px" class="api-keys">
    <NAlert v-if="loadError" type="error" :bordered="false">{{ loadError }}</NAlert>
    <template v-else>
      <NAlert type="info" :bordered="false" class="keys-note">
        配置分两层：<b>当前账户</b>的行保存后<b>立即生效</b>，只影响
        <code>{{ keyStatus?.accountId || '当前账户' }}</code>；
        <b>全局</b>的行写入 <code>{{ keyStatus?.configPath || 'config.json' }}</code>，
        <b>重启后端后生效</b>。账户未配置时自动使用全局值。
        密钥只显示掩码；模型与网关显示明文，方便直接编辑。
        <router-link to="/setup" style="margin-left:8px">
          <NButton size="tiny" secondary>重新运行设置向导</NButton>
        </router-link>
      </NAlert>

      <div v-if="accountFields.length" class="key-group">
        <div class="group-title">当前账户（{{ keyStatus?.accountId }}）</div>
        <div v-for="f in accountFields" :key="draftId(f)" class="key-row">
          <div class="key-head">
            <span class="key-label">{{ f.label }}</span>
            <NTag size="tiny" :bordered="false" :type="f.configured ? 'success' : 'default'">
              {{ f.configured ? '本账户已配置' : '使用全局' }}
            </NTag>
            <span class="key-source">{{ f.source }}</span>
            <span v-if="f.secret && f.configured" class="key-masked">{{ f.masked }}</span>
          </div>
          <div class="key-usage">{{ f.usage }} · 影响：{{ f.requiredFor }}</div>
          <div class="key-input-row">
            <NInput v-model:value="drafts[draftId(f)]"
              :type="f.secret ? 'password' : 'text'"
              :show-password-on="f.secret ? 'click' : undefined"
              size="small"
              :placeholder="f.secret
                ? (f.configured ? '输入新值（留空不修改）' : '粘贴本账户的密钥')
                : '留空使用全局；填写后立即生效'" />
            <NButton size="small" type="primary" :disabled="busy || !drafts[draftId(f)]"
              :loading="saving === draftId(f)" @click="saveKey(f)">保存</NButton>
            <NButton size="small" quaternary :disabled="busy || !f.configured"
              :loading="clearing === draftId(f)" @click="clearKey(f)">恢复全局</NButton>
          </div>
          <div class="key-hint">{{ f.hint }}</div>
        </div>
      </div>

      <div class="key-group">
        <div class="group-title">全局（所有账户共享{{ keyStatus?.cloud ? '，云部署由运维统一配置' : '' }}）</div>
        <NAlert v-if="keyStatus?.cloud" type="warning" :bordered="false" class="keys-note">
          云部署下不能从这里修改全局配置；请为当前账户单独保存。
        </NAlert>
        <div v-for="f in globalFields" :key="draftId(f)" class="key-row">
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
            <NInput v-model:value="drafts[draftId(f)]" type="password" show-password-on="click"
              size="small" :disabled="keyStatus?.cloud"
              :placeholder="f.configured ? '输入新值（留空不修改）' : '粘贴密钥'" />
            <NButton size="small" type="primary"
              :disabled="busy || keyStatus?.cloud || !drafts[draftId(f)]"
              :loading="saving === draftId(f)" @click="saveKey(f)">保存</NButton>
            <NButton size="small" quaternary :disabled="busy || keyStatus?.cloud || !f.configured"
              :loading="clearing === draftId(f)" @click="clearKey(f)">清除</NButton>
          </div>
          <div class="key-hint">{{ f.hint }}</div>
        </div>
      </div>
    </template>
  </NCard>

  <div style="margin-top:16px">
    <SiteRecipes />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { NAlert, NButton, NCard, NInput, NSpace, NSelect, NTag, useMessage } from 'naive-ui'
import { useSetupStore } from '../stores/setup'
import { useUiStore } from '../stores/ui'
import { api } from '../api/client'
import type { SettingKey, SettingKeys, SettingKeysSaved } from '../api/generated'
import SiteRecipes from '../components/SiteRecipes.vue'

const uiStore = useUiStore()
const setupStore = useSetupStore()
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

const accountFields = computed(() =>
  (keyStatus.value?.fields || []).filter((f) => f.scope === 'account'))
const globalFields = computed(() =>
  (keyStatus.value?.fields || []).filter((f) => f.scope !== 'account'))

/** 同一个 key 在两层各有一行 → 草稿必须按作用域分开存。 */
function draftId(f: SettingKey): string {
  return `${f.scope}:${f.key}`
}

function apply(saved: SettingKeysSaved): void {
  keyStatus.value = {
    configPath: saved.configPath,
    accountId: saved.accountId ?? keyStatus.value?.accountId ?? null,
    cloud: keyStatus.value?.cloud ?? false,
    restartRequired: saved.restartRequired,
    fields: saved.fields,
  }
  for (const f of saved.fields) {
    const id = draftId(f)
    if (!f.secret) drafts[id] = f.configured ? f.value : ''
  }
}

async function loadKeys(): Promise<void> {
  try {
    const data = await api.get<SettingKeys>('/api/settings/keys')
    keyStatus.value = data
    for (const f of data.fields || []) {
      const id = draftId(f)
      if (!(id in drafts)) {
        drafts[id] = !f.secret && f.configured ? f.value : ''
      }
    }
  } catch (e: any) {
    loadError.value = '读取密钥配置失败：' + (e?.message || '网络错误')
  }
}

async function saveKey(f: SettingKey): Promise<void> {
  const id = draftId(f)
  const value = (drafts[id] || '').trim()
  if (!value) return
  saving.value = id
  busy.value = true
  try {
    const saved = await api.put<SettingKeysSaved>('/api/settings/keys', {
      scope: f.scope,
      values: { [f.key]: value },
    })
    apply(saved)
    drafts[id] = ''
    if (f.scope === 'account') await setupStore.load()
    message.success(f.scope === 'account' ? '已保存，立即生效' : '已保存，重启后端后生效')
  } catch (e: any) {
    message.error('保存失败：' + (e?.message || '网络错误'))
  } finally {
    saving.value = ''
    busy.value = false
  }
}

async function clearKey(f: SettingKey): Promise<void> {
  const id = draftId(f)
  clearing.value = id
  busy.value = true
  try {
    const saved = await api.put<SettingKeysSaved>('/api/settings/keys', {
      scope: f.scope,
      clear: [f.key],
    })
    apply(saved)
    if (f.scope === 'account') await setupStore.load()
    message.success(f.scope === 'account'
      ? '已清除，本账户将使用全局值'
      : '已清除；若环境变量仍提供该值，会继续生效')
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
.key-group + .key-group {
  margin-top: 18px;
}
.group-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--n-text-color-2, #666);
  margin-bottom: 4px;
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
