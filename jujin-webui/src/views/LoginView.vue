<template>
  <div class="login-page">
    <NCard class="login-card" title="登录 jujin Agent">
      <p class="sub">使用云账户登录后进入工作台。</p>
      <NForm @submit.prevent="submit">
        <NFormItem label="用户名">
          <NInput v-model:value="username" autocomplete="username" placeholder="username" />
        </NFormItem>
        <NFormItem label="密码">
          <NInput v-model:value="password" type="password" show-password-on="click"
            autocomplete="current-password" placeholder="password" @keyup.enter="submit" />
        </NFormItem>
        <NAlert v-if="error" type="error" :show-icon="false" class="err">{{ error }}</NAlert>
        <NButton type="primary" block :loading="busy" attr-type="submit">登录</NButton>
      </NForm>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NAlert, NButton, NCard, NForm, NFormItem, NInput } from 'naive-ui'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')

async function submit() {
  if (busy.value) return
  if (!username.value.trim() || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  busy.value = true
  error.value = ''
  try {
    await auth.login(username.value.trim(), password.value)
    const target = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    await router.replace(target)
  } catch (e: any) {
    error.value = e?.message || '登录失败'
  } finally {
    busy.value = false
  }
}
</script>

<style scoped>
.login-page { height: 100%; display: flex; align-items: center; justify-content: center; padding: 24px; }
.login-card { width: min(420px, 100%); }
.sub { margin: 0 0 18px; color: #888; font-size: 13px; }
.err { margin-bottom: 12px; }
</style>
