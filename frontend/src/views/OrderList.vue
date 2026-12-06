<script setup>
// 我的订单页：看自己抢到过什么、哪些待支付、还剩多久支付
import { ref, onMounted, onUnmounted } from 'vue'
import { getMyOrders, payOrder, cancelOrder } from '../api'
import { showToast } from '../toast'
import { getUserId } from '../user'

const userId = ref(getUserId())
const orders = ref([])
const loading = ref(false)
const payingNo = ref('')     // 正在支付的那一单，防止重复点击
const cancelingNo = ref('')  // 正在取消的那一单

// ---------- 支付倒计时 ----------
// 基准：接口返回 remainSeconds 的那一刻，同时记下当时的本地时间
// 之后每秒用「基准秒数 - 已经过去多少秒」重算，误差不累积
const fetchedAt = ref(Date.now())
const now = ref(Date.now())
let timer = null
let lastAutoRefresh = 0      // 自动刷新节流，避免每秒都请求后端

async function loadOrders(silent = false) {
  if (!silent) loading.value = true
  try {
    const res = await getMyOrders(userId.value)
    if (res.data.code === 200) {
      orders.value = res.data.data || []
      fetchedAt.value = Date.now()          // 基准时间跟着接口一起更新
    } else if (!silent) {
      showToast(res.data.message || '订单加载失败', 'error')
    }
  } catch (e) {
    if (!silent) showToast('网络异常，请稍后重试', 'error')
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
    const hasExpired = orders.value.some(o => o.status === 0 && remainOf(o) === 0)
    if (hasExpired && Date.now() - lastAutoRefresh > 5000) {
      lastAutoRefresh = Date.now()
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
  const elapsed = Math.floor((now.value - fetchedAt.value) / 1000)
  return Math.max(0, o.remainSeconds - elapsed)
}

// 秒 → "29:58"（支付时限只有 30 分钟，不需要小时位）
function fmtRemain(sec) {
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
  if (payingNo.value) return
  payingNo.value = o.orderNo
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
    payingNo.value = ''
  }
}

async function handleCancel(o) {
  if (cancelingNo.value) return          // 防连点：上一单还在取消中就直接退出

  // confirm 是浏览器自带的方法，弹一个「确定/取消」的原生对话框，
  // 用户点「确定」返回 true，点「取消」返回 false。
  // 这里必须二次确认：取消之后一人一单的标记不会释放，这一单就真的没机会了。
  if (!confirm('取消后不可恢复，同一商品也无法再次抢购，确定要取消吗？')) return

  cancelingNo.value = o.orderNo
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
    cancelingNo.value = ''                  // 不管成功还是抛异常，都要把状态清掉，否则按钮永远卡在"取消中…"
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
              <b class="mono" :class="{ urgent: remainOf(o) <= 300 }">{{ fmtRemain(remainOf(o)) }}</b>
            </div>
            <div class="pay-group">
              <button
                class="btn btn-ghost cancel-btn"
                :disabled="!!payingNo || !!cancelingNo"
                @click="handleCancel(o)"
              >{{ cancelingNo === o.orderNo ? '取消中…' : '取消订单' }}</button>

              <button
                class="btn btn-primary pay-btn"
                :disabled="!!payingNo || !!cancelingNo"
                @click="handlePay(o)"
              >{{ payingNo === o.orderNo ? '处理中…' : '立即支付' }}</button>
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

/* ---------- 订单卡片 ---------- */
.list { display: flex; flex-direction: column; gap: 14px; }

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
