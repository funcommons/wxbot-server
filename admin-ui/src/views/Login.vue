<template>
  <main class="login-wrap">
    <FcSectionCard class="login-card">
      <div class="login-head">
        <h1 class="login-title">{{ t('login.title') }}</h1>
        <FcButton variant="text" size="sm" class="lang-btn" :title="t('nav.langTip')" @click="switchLocale">
          {{ t('nav.langSwitch') }}
        </FcButton>
      </div>
      <div class="login-hint">{{ t('login.hint') }}</div>
      <el-form label-position="top" @submit.prevent="onConnect">
        <FcFormItem :label="t('login.staticToken')">
          <FcInput v-model="token" type="password" show-password clearable placeholder="wxbot-admin-2026" />
        </FcFormItem>
        <FcButton variant="primary" class="login-btn" :loading="busy" @click="onConnect">
          {{ t('login.connect') }}
        </FcButton>
      </el-form>
    </FcSectionCard>
  </main>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSectionCard, FcFormItem, FcInput, FcButton } from '@/components/sdk'
import { useAuthStore } from '@/store/auth'
import { requestData } from '@/api/msg'
import { switchLocale } from '@/i18n'

const { t } = useI18n()
const router = useRouter()
const route = useRoute()
const auth = useAuthStore()
const token = ref('')
const busy = ref(false)

async function onConnect() {
  if (!token.value.trim()) return
  busy.value = true
  try {
    auth.login(token.value)
    // 校验固定 token 是否被服务端接受：一次查询就是一次完整鉴权
    await requestData<unknown>('account.list', { page: 1, page_size: 1 })
    router.push(String(route.query.back || '/dashboard'))
  } catch {
    auth.logout()
    ElMessage.error(t('login.invalid'))
  } finally {
    busy.value = false
  }
}
</script>

<style scoped lang="scss">
.login-wrap { display: flex; align-items: center; justify-content: center; height: 100vh; }
.login-card { width: min(420px, calc(100vw - 40px)); padding: 8px; }
.login-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; }
.login-title { margin: 0; font-size: 18px; font-weight: 700; color: var(--app-text); }
.login-hint { font-size: 12px; color: var(--app-text-secondary); margin-bottom: 16px; }
.login-btn { width: 100%; margin-top: 8px; }
</style>
