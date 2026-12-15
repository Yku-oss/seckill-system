<script setup>
// 我的订单页：看自己抢到过什么、哪些待支付、还剩多久支付
import { ref, onMounted, onUnmounted } from 'vue'
import { getMyOrders, payOrder, cancelOrder } from '../api'
import { showToast } from '../toast'
import { getUserId } from '../user'

const userId = ref(getUserId())
const orders = ref([])
const loading = ref(false)
// 正在处理中的订单号集合：按订单维度防重复点击，点一单不会把别的单也变灰。
// Vue 3 的 ref 包 Set 是响应式的，add/delete 会触发视图更新。
const payingNos = ref(new Set())
const cancelingNos = ref(new Set())
function isBusy(o) {
  return payingNos.value.has(o.orderNo) || cancelingNos.value.has(o.orderNo)
}

// ---------- 状态筛选 + 分页 ----------
// status: null=全部 / 0待支付 / 1已支付 / 2已取消
const activeStatus = ref(null)
const page = ref(1)
const pageSize = 20
const hasMore = ref(false)
const tabs = [
  { value: null, label: '全部' },
  { value: 0, label: '待支付' },
  { value: 1, label: '已支付' },
  { value: 2, label: '已取消' }
]

function switchStatus(value) {
  if (activeStatus.value === value) return
  activeStatus.value = value
  page.value = 1
  loadOrders()
}

function nextPage() { page.value += 1; loadOrders() }
function prevPage() { if (page.value > 1) { page.value -= 1; loadOrders() } }

// ---------- 支付倒计时 ----------
// 基准：接口返回 remainSeconds 的那一刻，同时记下当时的本地时间
// 之后每秒用「基准秒数 - 已经过去多少秒」重算，误差不累积
const fetchedAt = ref(Date.now())
const now = ref(Date.now())
let timer = null
let lastAutoRefresh = 0      // 自动刷新节流，避免每秒都请求后端
// 倒计时归零后自动回查的次数上限。后端若一直返回 status=0 + remainSeconds=0，
// 没有上限的话页面会每 5 秒请求一次、永不停止。到上限就停手，提示用户手动刷新。
let expiredRefreshCount = 0
const MAX_EXPIRED_REFRESH = 12   // 12 次 × 5 秒 ≈ 1 分钟
const expiredStopped = ref(false)

// 本地倒计时真正走到 0 才算需要回查；remainOf 对 status≠0 / null 返回 null，天然排除
function hasExpiredPending() {
  return orders.value.some(o => remainOf(o) === 0)
}

async function loadOrders(silent = false) {
  if (!silent) loading.value = true
  try {
    const params = { page: page.value, pageSize }
    if (activeStatus.value !== null) params.status = activeStatus.value
    const res = await getMyOrders(params)
    if (res.data.code === 200) {
      orders.value = res.data.data || []
      hasMore.value = orders.value.length === pageSize   // 拉满一页就认为还有下一页
      fetchedAt.value = Date.now()          // 基准时间跟着接口一起更新
      // 后端状态推进了（不再有归零待支付单）就把回查计数清零，下次归零可重新回查
      if (!hasExpiredPending()) {
        expiredRefreshCount = 0
        expiredStopped.value = false
      }
    } else if (!silent) {
      showToast(res.data.message || '订单加载失败', 'error')
    }
  } catch (e) {
    // 后端已把业务码映射成真实 HTTP 状态（429/404/500），这里读响应体 message 更准确
    if (!silent) showToast(e.response?.data?.message || '网络异常，请稍后重试', 'error')
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadOrders()
  timer = setInterval(() => {
    now.value = Date.now()

    // 倒计时归零 ≠ 订单已经取消：真正取消的是延迟队列（TTL + 死信），
    // 可能比倒计时晚几秒。所以归零后要去问后端，而不是自己把卡片改成"已取消"。
    // 加 5 秒节流：否则归零后的每一秒都会发一次请求。
    if (expiredStopped.value) return   // 到上限后不再自动回查，等用户手动触发
    if (hasExpiredPending() && Date.now() - lastAutoRefresh > 5000) {
      expiredRefreshCount += 1
      lastAutoRefresh = Date.now()
      if (expiredRefreshCount >= MAX_EXPIRED_REFRESH) expiredStopped.value = true
      loadOrders(true)
    }
  }, 1000)
})

onUnmounted(() => {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
})

// 待支付剩余秒数；null 表示这一单不需要倒计时（已支付/已取消）
function remainOf(o) {
  if (o.status !== 0 || o.remainSeconds == null) return null
  // clamp 到 0：刚 load 完 fetchedAt 可能比 now 的上一秒快照新，负数会让倒计时倒着走
  const elapsed = Math.max(0, Math.floor((now.value - fetchedAt.value) / 1000))
  return Math.max(0, o.remainSeconds - elapsed)
}

// 秒 → "29:58"（支付时限只有 30 分钟，不需要小时位）
function fmtRemain(sec) {
  if (sec == null) return '--:--'   // 后端没给倒计时，别显示成会误导人的 00:00
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

function statusOf(o) {
  if (o.status === 0) return { text: '待支付', cls: 'wait' }
  if (o.status === 1) return { text: '已支付', cls: 'on' }
  if (o.status === 2) return { text: '已取消', cls: 'off' }
  return { text: '已关闭', cls: 'off' }
}

// 后端返回的时间形如 "2026-12-05T16:55:29"，不带时区标记。
// MySQL 容器已经统一成东八区（本地和线上都是），存的本来就是本地时间，
// 所以直接按本地时间解析即可 —— 不要加 'Z'，那会当成 UTC 再多加 8 小时。
function fmtTime(s) {
  if (!s) return '—'
  const d = new Date(s)
  if (isNaN(d.getTime())) return s.replace('T', ' ').slice(5, 16)   // 解析失败就原样截断，别让页面崩
  const p = n => String(n).padStart(2, '0')
  return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

// 取消原因文案：有 closeTime 说明是主动/任务关闭的，没时间就是等它超时
function closedText(o) {
  if (o.closeTime) return `${fmtTime(o.closeTime)} 关闭`
  return '超时未支付，已自动取消'
}

async function handlePay(o) {
  if (isBusy(o)) return          // 只拦「这一单」，别的订单照常可点
  payingNos.value.add(o.orderNo)
  try {
    const res = await payOrder(o.orderNo)
    if (res.data.code === 200) {
      showToast('支付成功', 'ok')
    } else {
      showToast(res.data.message || '支付失败', 'error')
    }
    // 无论成败都以服务端状态为准，重新拉一次
    await loadOrders(true)
  } catch (e) {
    showToast(e.response?.data?.message || '网络异常，请稍后重试', 'error')
  } finally {
    payingNos.value.delete(o.orderNo)   // 只清这一单，不碰别的订单
  }
}

async function handleCancel(o) {
  if (isBusy(o)) return                  // 只拦「这一单」，别的订单照常可点

  // confirm 是浏览器自带的方法，弹一个「确定/取消」的原生对话框，
  // 用户点「确定」返回 true，点「取消」返回 false。
  // 这里必须二次确认：取消之后一人一单的标记不会释放，这一单就真的没机会了。
  if (!confirm('取消后不可恢复，同一商品也无法再次抢购，确定要取消吗？')) return

  cancelingNos.value.add(o.orderNo)
  try {
    const res = await cancelOrder(o.orderNo)
    if (res.data.code === 200) {
      showToast('已取消，库存已释放', 'ok')     // ok 是绿色提示，和 error 的红色区分
    } else {
      showToast(res.data.message || '取消失败', 'error')
    }
    await loadOrders(true)                  // 无论成败都以服务端状态为准，重新拉一次
  } catch (e) {
    showToast(e.response?.data?.message || '网络异常，请稍后重试', 'error')
  } finally {
    cancelingNos.value.delete(o.orderNo)    // 不管成功还是异常都清掉，否则按钮永远卡在"取消中…"
  }
}


</script>

<template>
  <div class="page">
    <section
      class="head"
      v-motion
      :initial="{ opacity: 0, y: 22 }"
      :enter="{ opacity: 1, y: 0, transition: { duration: 550 } }"
    >
      <div>
        <h1>我的订单</h1>
        <p class="sub">待支付订单 30 分钟内未支付会自动取消，库存释放给其他人。</p>
      </div>
      <div class="who">
        <span class="who-label">当前身份</span>
        <b class="mono">#{{ userId }}</b>
      </div>
    </section>

    <!-- 状态筛选 tab：切换后回到第 1 页重新拉 -->
    <div class="tabs">
      <button
        v-for="t in tabs"
        :key="String(t.value)"
        :class="['tab', { active: activeStatus === t.value }]"
        @click="switchStatus(t.value)"
      >{{ t.label }}</button>
    </div>

    <div v-if="loading" class="empty">加载中…</div>

    <div v-else-if="orders.length" class="list">
      <article
        v-for="(o, i) in orders"
        :key="o.orderNo"
        class="order"
        v-motion
        :initial="{ opacity: 0, y: 20 }"
        :enter="{ opacity: 1, y: 0, transition: { duration: 450, delay: 140 + i * 70 } }"
      >
        <div class="order-main">
          <div class="order-head">
            <h3 class="order-name">{{ o.goodsName || '商品已下架' }}</h3>
            <span :class="['tag', statusOf(o).cls]">{{ statusOf(o).text }}</span>
          </div>
          <div class="order-meta">
            <span class="mono">NO.{{ o.orderNo }}</span>
            <span class="dot">·</span>
            <span>下单 {{ fmtTime(o.createTime) }}</span>
          </div>
        </div>

        <div class="order-side">
          <!-- 待支付：倒计时 + 支付按钮 -->
          <template v-if="o.status === 0">
            <div class="remain">
              <span class="remain-label">剩余支付时间</span>
              <b class="mono" :class="{ urgent: remainOf(o) != null && remainOf(o) <= 300 }">{{ fmtRemain(remainOf(o)) }}</b>
            </div>
            <div class="pay-group">
              <button
                class="btn btn-ghost cancel-btn"
                :disabled="isBusy(o)"
                @click="handleCancel(o)"
              >{{ cancelingNos.has(o.orderNo) ? '取消中…' : '取消订单' }}</button>

              <button
                class="btn btn-primary pay-btn"
                :disabled="isBusy(o)"
                @click="handlePay(o)"
              >{{ payingNos.has(o.orderNo) ? '处理中…' : '立即支付' }}</button>
            </div>
          </template>

          <!-- 已支付 -->
          <div v-else-if="o.status === 1" class="done">
            {{ o.payTime ? '已于 ' + fmtTime(o.payTime) + ' 支付' : '已支付' }}
          </div>

          <!-- 已取消 / 已关闭 -->
          <div v-else class="done muted">{{ closedText(o) }}</div>
        </div>
      </article>

      <!-- 分页：一人一单场景下通常只有一页，但订单多时仍能翻 -->
      <div class="pager">
        <button class="btn btn-ghost" :disabled="page <= 1" @click="prevPage">← 上一页</button>
        <span class="pager-info">第 {{ page }} 页</span>
        <button class="btn btn-ghost" :disabled="!hasMore" @click="nextPage">下一页 →</button>
      </div>
    </div>

    <div v-else class="empty-box">
      <p>还没有订单</p>
      <router-link to="/" class="btn btn-ghost">去逛逛 →</router-link>
    </div>
  </div>
</template>

<style scoped>
.page { max-width: 900px; margin: 0 auto; padding: 56px 32px 96px; }

/* ---------- 页头 ---------- */
.head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
  padding-bottom: 28px;
  margin-bottom: 30px;
  border-bottom: 1px solid var(--line);
}

.head h1 {
  margin: 0 0 10px;
  font-size: clamp(28px, 4vw, 40px);
  line-height: 1.1;
  letter-spacing: -.03em;
  font-weight: 700;
}

.sub { margin: 0; font-size: 13px; line-height: 1.7; color: var(--text-2); }

.who { flex: none; text-align: right; }

.who-label {
  display: block;
  margin-bottom: 6px;
  font: 500 10px var(--mono);
  letter-spacing: .16em;
  text-transform: uppercase;
  color: var(--text-3);
}

.who b { font-size: 16px; color: var(--brand); letter-spacing: .02em; }

/* ---------- 状态筛选 tab ---------- */
.tabs { display: flex; gap: 8px; margin-bottom: 20px; flex-wrap: wrap; }
.tab {
  padding: 7px 15px;
  font-size: 12px;
  border-radius: 6px;
  border: 1px solid var(--line);
  background: transparent;
  color: var(--text-2);
  cursor: pointer;
  transition: border-color .2s, color .2s, background .2s;
}
.tab:hover { border-color: rgba(230, 184, 119, .3); }
.tab.active {
  color: var(--brand);
  border-color: rgba(230, 184, 119, .45);
  background: rgba(230, 184, 119, .1);
}

/* ---------- 订单卡片 ---------- */
.list { display: flex; flex-direction: column; gap: 14px; }

/* ---------- 分页 ---------- */
.pager { display: flex; align-items: center; justify-content: center; gap: 18px; margin-top: 8px; }
.pager .btn { height: 36px; padding: 0 16px; font-size: 12px; }
.pager .btn:disabled { opacity: .4; cursor: not-allowed; }
.pager-info { font-size: 12px; color: var(--text-3); font-variant-numeric: tabular-nums; }

.order {
  display: flex;
  align-items: center;
  gap: 24px;
  padding: 22px 24px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: linear-gradient(180deg, rgba(255, 255, 255, .022), rgba(255, 255, 255, .008));
  transition: border-color .25s var(--ease);
}

.order:hover { border-color: rgba(230, 184, 119, .28); }

.order-main { flex: 1; min-width: 0; }

.order-head {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
}

.order-name {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -.01em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tag {
  flex: none;
  font: 600 10px var(--mono);
  letter-spacing: .1em;
  padding: 4px 9px;
  border-radius: 4px;
  border: 1px solid transparent;
}
.tag.on { color: var(--ok); border-color: rgba(78, 207, 138, .28); background: rgba(78, 207, 138, .08); }
.tag.wait { color: var(--brand); border-color: rgba(230, 184, 119, .3); background: rgba(230, 184, 119, .08); }
.tag.off { color: var(--text-3); border-color: var(--line); background: rgba(255, 255, 255, .03); }

.order-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-3);
  flex-wrap: wrap;
}

.order-meta .mono { letter-spacing: .04em; word-break: break-all; }
.order-meta .dot { opacity: .5; }

/* ---------- 右侧操作区 ---------- */
.order-side {
  flex: none;
  display: flex;
  align-items: center;
  gap: 20px;
}

.remain { text-align: right; }

.remain-label {
  display: block;
  margin-bottom: 5px;
  font-size: 11px;
  color: var(--text-3);
}

.remain b {
  font-size: 21px;
  line-height: 1;
  font-variant-numeric: tabular-nums;
  letter-spacing: -.01em;
  color: var(--text);
}

/* 最后 5 分钟变红，提醒该付钱了 */
.remain b.urgent { color: #e56a5a; }

/* 支付/取消两个按钮并排：取消是次要动作，用灰色描边，别抢「立即支付」的视觉重心 */
.pay-group { display: flex; align-items: center; gap: 10px; }

.pay-btn { height: 40px; padding: 0 22px; font-size: 13px; }
.cancel-btn { height: 40px; padding: 0 18px; font-size: 13px; }

.pay-btn:disabled,
.cancel-btn:disabled { opacity: .45; cursor: not-allowed; filter: grayscale(.5); }

.done { font-size: 12px; color: var(--text-3); }
.done.muted { opacity: .85; }

/* ---------- 空状态 ---------- */
.empty { color: var(--text-3); text-align: center; padding: 72px 0; font-size: 13px; }

.empty-box { text-align: center; padding: 88px 0; }
.empty-box p { margin: 0 0 22px; color: var(--text-3); font-size: 14px; }

@media (max-width: 720px) {
  .page { padding: 36px 20px 72px; }
  .head { flex-direction: column; align-items: flex-start; gap: 16px; }
  .who { text-align: left; }
  .order { flex-direction: column; align-items: stretch; gap: 18px; }
  .order-side { justify-content: space-between; }
  .remain { text-align: left; }
}
</style>
