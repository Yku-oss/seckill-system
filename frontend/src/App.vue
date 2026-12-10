import { ref, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { toast, hideToast } from './toast'
import { getToken, clearToken } from './user'

const router = useRouter()
const route = useRoute()
const logged = ref(!!getToken())

watch(() => route.fullPath, () => { logged.value = !!getToken() })

function logout() {
clearToken()
router.push('/login')
}



<script setup>
// 根组件：渲染路由页面，并给全站套一层统一的顶部品牌栏
import { toast, hideToast } from './toast'
</script>

<template>
  <div class="app">
    <header class="topbar">
      <div class="topbar-inner">
        <router-link to="/" class="brand">
          <span class="brand-mark">⚡</span>
          <span class="brand-text">FLASH SALE<span class="brand-dot">.</span></span>
        </router-link>
        <div class="topbar-meta">
          <span class="topbar-note">限时抢购 · 每人限购一件</span>
          <router-link to="/orders" class="topbar-nav">我的订单</router-link>
          <router-link v-if="!logged" to="/login" class="topbar-nav">登录</router-link>
          <button v-else class="topbar-nav" @click="logout"
                  style="background:none;border:none;color:inherit;cursor:pointer">退出</button>

        </div>
      </div>
    </header>

    <main class="main">
      <router-view />
    </main>

    <footer class="footer">Flash Sale · 限时抢购</footer>

    <!-- 全局轻提示：任意组件调 showToast() 都会在这里出现 -->
    <transition name="toast-fade">
      <div v-if="toast" :class="['toast', `toast-${toast.type}`]" @click="hideToast">
        <span class="toast-icon">{{ toast.type === 'ok' ? '✓' : toast.type === 'info' ? 'i' : '!' }}</span>
        <span class="toast-msg">{{ toast.message }}</span>
      </div>
    </transition>
  </div>
</template>
