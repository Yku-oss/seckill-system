import { createRouter, createWebHistory } from 'vue-router'
import GoodsList from '../views/GoodsList.vue'
import GoodsDetail from '../views/GoodsDetail.vue'
import OrderList from '../views/OrderList.vue'
import Login from '../views/Login.vue'
import { getToken } from '../user'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', component: GoodsList },
    { path: '/goods/:id', component: GoodsDetail },
    { path: '/orders', component: OrderList, meta: { requiresAuth: true } },
    { path: '/login', component: Login }
  ]
})

router.beforeEach((to, from, next) => {
  if (to.meta.requiresAuth && !getToken()) {
    next({ path: '/login', query: { redirect: to.fullPath } })
  } else {
    next()
  }
})

export default router
