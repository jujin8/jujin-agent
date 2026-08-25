import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { darkTheme, lightTheme } from 'naive-ui'

const warmLight = {
  common: {
    primaryColor: '#D4850A',
    primaryColorHover: '#E8963E',
    primaryColorPressed: '#B8730A',
    primaryColorSuppl: '#F0C060',
    infoColor: '#D4A24E',
    successColor: '#7A9D54',
    warningColor: '#D4850A',
    errorColor: '#C0503C',
    bodyColor: '#FFF8F2',
    cardColor: '#FFFFFF',
    popoverColor: '#FFFFFF',
    inputColor: '#FFFBF7',
    modalColor: '#FFFFFF',
    tableColor: '#FFFDF9',
    textColor1: '#3D2B14',
    textColor2: '#5C4220',
    textColor3: '#8B7355',
    borderColor: '#333333',
    dividerColor: '#F0E0D0',
    closeColor: '#8B7355',
    closeColorHover: '#5C4220',
  },
}

/** localStorage 键名唯一来源 — 视图不得自行硬编码。 */
export const LS_KEYS = {
  defaultMarket: 'defaultMarket',
  defaultInvestStyle: 'defaultInvestStyle',
  defaultDiagMode: 'defaultDiagMode',
} as const

export const useUiStore = defineStore('ui', () => {
  const isLight = ref(false)

  const defaultMarket = ref<'CN' | 'US' | 'HK'>(
    (localStorage.getItem(LS_KEYS.defaultMarket) as 'CN' | 'US' | 'HK') || 'CN'
  )
  const defaultInvestStyle = ref(
    localStorage.getItem(LS_KEYS.defaultInvestStyle) || 'value'
  )
  const defaultDiagMode = ref(
    localStorage.getItem(LS_KEYS.defaultDiagMode) || 'full'
  )

  const currentTheme = computed(() =>
    isLight.value ? Object.assign({}, lightTheme, warmLight) : darkTheme
  )

  function toggleTheme() {
    isLight.value = !isLight.value
  }

  /** 持久化默认市场 — store 状态与 localStorage 单点同步。 */
  function setDefaultMarket(v: 'CN' | 'US' | 'HK') {
    defaultMarket.value = v
    localStorage.setItem(LS_KEYS.defaultMarket, v)
  }
  /** 持久化默认诊股模式。 */
  function setDefaultDiagMode(v: string) {
    defaultDiagMode.value = v
    localStorage.setItem(LS_KEYS.defaultDiagMode, v)
  }
  /** 持久化投资风格。 */
  function setDefaultInvestStyle(v: string) {
    defaultInvestStyle.value = v
    localStorage.setItem(LS_KEYS.defaultInvestStyle, v)
  }

  return {
    isLight,
    currentTheme,
    toggleTheme,
    defaultMarket,
    defaultInvestStyle,
    defaultDiagMode,
    setDefaultMarket,
    setDefaultDiagMode,
    setDefaultInvestStyle,
  }
})
