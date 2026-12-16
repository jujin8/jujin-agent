import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import { configureApiHost } from './api/client'
import { loadHostProfile, LOCAL_HOST_FALLBACK } from './api/host'
import { useAuthStore } from './stores/auth'

const app = createApp(App)
const pinia = createPinia()
app.use(pinia)

async function bootstrap() {
  let profile = LOCAL_HOST_FALLBACK
  try {
    profile = await loadHostProfile()
  } catch (e) {
    console.warn('[host] /meta unavailable, falling back to local', e)
  }
  configureApiHost(profile)
  const auth = useAuthStore(pinia)
  auth.configure(profile)

  if (auth.requiresLogin && auth.accessToken) {
    try { await auth.fetchMe() } catch { auth.clear() }
  }

  router.beforeEach((to) => {
    if (to.name === 'Login') {
      return auth.requiresLogin && !auth.isAuthenticated ? true : { name: 'Home' }
    }
    if (auth.requiresLogin && !auth.isAuthenticated) {
      return { name: 'Login', query: { redirect: to.fullPath } }
    }
    if (auth.isCloud) {
      if (to.meta.localOnly) return { name: 'Home' }
      const capability = typeof to.meta.capability === 'string' ? to.meta.capability : ''
      if (capability && !auth.can(capability)) return { name: 'Home' }
    }
    return true
  })

  window.addEventListener('jujin:auth-lost', () => {
    if (router.currentRoute.value.name !== 'Login') {
      router.replace({ name: 'Login', query: { redirect: router.currentRoute.value.fullPath } })
    }
  })

  app.use(router)
  await router.isReady()
  app.mount('#app')
}

void bootstrap().catch((e) => {
  console.error('[bootstrap] 初始化失败', e)
  const root = document.getElementById('app')
  if (root) {
    root.textContent = '应用初始化失败，请刷新页面重试'
    root.setAttribute('role', 'alert')
    root.setAttribute('style',
      'display:flex;align-items:center;justify-content:center;min-height:100vh;font-family:sans-serif')
  }
})
