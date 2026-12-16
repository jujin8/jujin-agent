import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { AuthProfile, TokenPair } from '../api/bff-generated'
import type { HostProfile } from '../api/host'
import { api, setAccessToken, setUnauthorizedHandler } from '../api/client'

const STORAGE_KEY = 'jujin.host.auth'

interface StoredAuth {
  accessToken: string
  refreshToken: string
}

export const useAuthStore = defineStore('auth', () => {
  const profile = ref<HostProfile | null>(null)
  const accessToken = ref<string | null>(null)
  const refreshToken = ref<string | null>(null)
  const user = ref<AuthProfile | null>(null)
  let refreshing: Promise<void> | null = null

  const requiresLogin = computed(() => profile.value?.auth.mode === 'bearer')
  const isAuthenticated = computed(() => !requiresLogin.value || !!accessToken.value)
  const isCloud = computed(() => profile.value?.host === 'cloud')

  function can(capability: string): boolean {
    if (!profile.value || profile.value.host === 'local') return true
    return profile.value.capabilities.includes(capability)
  }

  function configure(host: HostProfile) {
    profile.value = host
    restore()
    setAccessToken(accessToken.value)
    installUnauthorizedHandler()
  }

  function restore() {
    if (typeof sessionStorage === 'undefined') return
    try {
      const raw = sessionStorage.getItem(STORAGE_KEY)
      if (!raw) return
      const saved = JSON.parse(raw) as StoredAuth
      accessToken.value = saved.accessToken || null
      refreshToken.value = saved.refreshToken || null
      setAccessToken(accessToken.value)
    } catch {
      clear()
    }
  }

  function persist(tokens: TokenPair) {
    accessToken.value = tokens.accessToken
    refreshToken.value = tokens.refreshToken
    setAccessToken(tokens.accessToken)
    if (typeof sessionStorage !== 'undefined') {
      sessionStorage.setItem(STORAGE_KEY, JSON.stringify({
        accessToken: tokens.accessToken,
        refreshToken: tokens.refreshToken,
      } satisfies StoredAuth))
    }
  }

  let generation = 0

  function clear() {
    generation++
    accessToken.value = null
    refreshToken.value = null
    user.value = null
    setAccessToken(null)
    if (typeof sessionStorage !== 'undefined') sessionStorage.removeItem(STORAGE_KEY)
  }

  async function login(username: string, password: string) {
    const loginPath = profile.value?.auth.login
    if (!loginPath) throw new Error('当前宿主未提供登录端点')
    const gen = ++generation
    const tokens = await api.post<TokenPair>(loginPath, { username, password }, { auth: false })
    if (gen !== generation) throw new Error('登录已取消')
    persist(tokens)
    try {
      await fetchMe()
    } catch (e) {
      // 登录本身已成功且 token 已保存；/me 偶发失败不能把用户留在登录页。
      console.warn('[auth] 读取账户信息失败', e)
    }
  }

  async function refresh() {
    if (refreshing) return refreshing
    const gen = generation
    refreshing = (async () => {
      const refreshPath = profile.value?.auth.refresh
      if (!refreshPath || !refreshToken.value) throw new Error('登录已过期')
      const tokens = await api.post<TokenPair>(refreshPath,
        { refreshToken: refreshToken.value }, { auth: false })
      // 刷新在途时用户已登出：不能再把新 token 写回存储。
      if (gen !== generation) throw new Error('登录已取消')
      persist(tokens)
    })().finally(() => { refreshing = null })
    return refreshing
  }

  async function fetchMe() {
    const mePath = profile.value?.auth.me
    if (!mePath || !accessToken.value) return
    user.value = await api.get<AuthProfile>(mePath)
  }

  async function logout() {
    const logoutPath = profile.value?.auth.logout
    const token = refreshToken.value
    try {
      if (logoutPath && token) await api.post(logoutPath, { refreshToken: token })
    } catch {
      // 本地登出始终成功
    } finally {
      clear()
    }
  }

  function installUnauthorizedHandler() {
    if (!requiresLogin.value) {
      setUnauthorizedHandler(null)
      return
    }
    setUnauthorizedHandler(async () => {
      try {
        await refresh()
        return accessToken.value
      } catch {
        clear()
        if (typeof window !== 'undefined') window.dispatchEvent(new Event('jujin:auth-lost'))
        return null
      }
    })
  }

  return {
    profile, accessToken, refreshToken, user,
    requiresLogin, isAuthenticated, isCloud,
    can, configure, restore, login, refresh, fetchMe, logout, clear,
  }
})
