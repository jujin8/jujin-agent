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

  <div style="margin-top:16px">
    <SiteRecipes />
  </div>
</template>

<script setup lang="ts">
import { NCard, NSpace, NSelect } from 'naive-ui'
import { useUiStore } from '../stores/ui'
import SiteRecipes from '../components/SiteRecipes.vue'

const uiStore = useUiStore()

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
</script>
