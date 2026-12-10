<script setup>
import { ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { login, register } from '../api'
import { setToken } from '../user'
import { showToast } from '../toast'

const router = useRouter()
const route = useRoute()

const mode = ref('login')   // 'login' | 'register'
const loading = ref(false)

const form = ref({
  username: '', password: '', email: '', phone: ''
})

async function submit() {
  if (loading.value) return
  if (!form.value.username || !form.value.password) {
    showToast('用户名和密码不能为空'); return
  }
  loading.value = true
  try {
    if (mode.value === 'login') {
      const res = await login(form.value.username, form.value.password)
      if (res.data.code === 200) {
        setToken(res.data.data)          // data 就是 token
        showToast('登录成功', 'ok')
        router.replace(route.query.redirect || '/')
      } else {
        showToast(res.data.message || '登录失败')
      }
    } else {
      const res = await register(
          form.value.username, form.value.password,
          form.value.email, form.value.phone
      )
      if (res.data.code === 200) {
        showToast('注册成功，请登录', 'ok')
        mode.value = 'login'
        form.value.password = ''
      } else {
        showToast(res.data.message || '注册失败')
      }
    }
  } catch (e) {
    showToast(e.response?.data?.message || '网络异常')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-wrap">
    <div class="login-card">
      <div class="tabs">
        <button :class="{ on: mode === 'login' }" @click="mode = 'login'">登录</button>
        <button :class="{ on: mode === 'register' }" @click="mode = 'register'">注册</button>
      </div>

      <label>用户名
        <input v-model="form.username" placeholder="用户名" autocomplete="username" />
      </label>

      <label>密码
        <input v-model="form.password" type="password" placeholder="至少 8 位"
               autocomplete="current-password" />
      </label>

      <template v-if="mode === 'register'">
        <label>邮箱
          <input v-model="form.email" placeholder="可留空" />
        </label>
        <label>手机号
          <input v-model="form.phone" placeholder="可留空" />
        </label>
      </template>

      <button class="submit" :disabled="loading" @click="submit">
        {{ loading ? '处理中…' : (mode === 'login' ? '登录' : '注册') }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.login-wrap { display: flex; justify-content: center; padding: 48px 16px; }
.login-card {
  width: 100%; max-width: 380px; padding: 24px;
  background: #171a21; border: 1px solid #262b36; border-radius: 12px;
}
.tabs { display: flex; gap: 8px; margin-bottom: 20px; }
.tabs button {
  flex: 1; padding: 9px; background: transparent; color: #8b93a7;
  border: 1px solid #262b36; border-radius: 8px; cursor: pointer; font-size: 14px;
}
.tabs button.on { background: #2b3340; color: #fff; border-color: #3a4557; }
label { display: block; margin-bottom: 14px; font-size: 13px; color: #8b93a7; }
label input {
  display: block; width: 100%; margin-top: 6px; padding: 10px 12px;
  background: #0f1218; border: 1px solid #262b36; border-radius: 8px;
  color: #e6e9ef; font-size: 14px; box-sizing: border-box;
}
label input:focus { outline: none; border-color: #4a6cf7; }
.submit {
  width: 100%; padding: 11px; margin-top: 6px;
  background: #4a6cf7; color: #fff; border: none;
  border-radius: 8px; font-size: 15px; cursor: pointer;
}
.submit:disabled { opacity: .6; cursor: not-allowed; }
</style>
