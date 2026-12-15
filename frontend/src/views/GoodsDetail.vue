<script setup>
// 商品详情页：看信息 → 抢购 → 成功弹单号 / 失败弹提示
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useRoute } from 'vue-router'
import { getGoodsById, doSeckill } from '../api.js'
import { showToast } from '../toast'
import { goodsImage } from '../goodsImage'

const route = useRoute()
const id = route.params.id

const buying = ref(false)
const orderResult = ref(null)
const loading = ref(false)
const goods = ref(null)

// ---------- 秒杀倒计时 ----------
const now = ref(Date.now())
let timer = null

onMounted(() => {
  getGoodsDetail()
  timer = setInterval(() => { now.value = Date.now() }, 1000)
})

onUnmounted(() => {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
})

// 把后端给的 startTime / endTime 字符串转成时间戳；拿不到就 0，避免乱比较
const startTs = computed(() => goods.value ? Date.parse(goods.value.startTime) || 0 : 0)
const endTs   = computed(() => goods.value ? Date.parse(goods.value.endTime)   || 0 : 0)

// 阶段：'waiting'（未开始）/ 'ongoing'（进行中）/ 'ended'（已结束）
// 时间拿不到时返回 'ongoing' 放行 —— 前端解析失败不该把用户永久挡在门外，
// 后端 Lua 里的时间窗才是最终裁决者，最坏情况只是点了收到一句提示。
const phase = computed(() => {
  if (!goods.value) return 'waiting'                    // 还没加载完，页面显示 loading，无所谓
  if (!startTs.value || !endTs.value) return 'ongoing'  // 时间解析失败 → 放行，交给后端判
  if (now.value < startTs.value)      return 'waiting'
  if (now.value >= endTs.value)       return 'ended'
  return 'ongoing'
})

// 当前阶段距离「下一个关键时间点」的剩余毫秒
const remain = computed(() => {
  if (phase.value === 'waiting') return Math.max(0, startTs.value - now.value)
  if (phase.value === 'ongoing') return Math.max(0, endTs.value - now.value)
  return 0
})

// 秒 → HH:MM:SS
const countdownText = computed(() => {
  const total = Math.floor(remain.value / 1000)
  const d = Math.floor(total / 86400)            // 整天的部分（86400 = 24×3600）
  const h = Math.floor((total % 86400) / 3600)   // 小时只留「天以内」的余数
  const m = Math.floor((total % 3600) / 60)
  const s = total % 60
  const hms = [h, m, s].map(n => String(n).padStart(2, '0')).join(':')
  return d > 0 ? `${d}天 ${hms}` : hms           // 有天就带上，没有就纯时分秒
})

// 给模板看的阶段标题
const phaseLabel = computed(() => {
  if (phase.value === 'waiting') return '距活动开始'
  if (phase.value === 'ongoing') return '距活动结束'
  return '活动已结束'
})

async function getGoodsDetail() {
  loading.value = true
  try {
    const res = await getGoodsById(id)
    goods.value = res.data.data
  } catch (e) {
    showToast('商品信息加载失败，请返回重试', 'error')
  } finally {
    loading.value = false
  }
}

async function handleBuy() {
  // 双保险：按钮虽然 disabled 了，但连点两下仍可能触发两次事件
  if (buying.value) return

  // 时间窗兜底：按钮虽然 disabled 了，但 devtools 里能手动去掉，这里再挡一次
  if (phase.value !== 'ongoing') {
    showToast(phase.value === 'waiting' ? '活动还未开始' : '活动已结束', 'error')
    return
  }

  if (!goods.value || goods.value.stock <= 0) {
    showToast('该商品已售罄', 'error')
    return
  }

  buying.value = true
  try {
    const res = await doSeckill(id)
    const body = res.data

    if (body.code === 200) {
      orderResult.value = body.data
      await getGoodsDetail()          // 抢完刷新库存
    } else {
      // 业务失败：每人限购一件 / 库存不足 / 活动未开始…
      // 后端把原因放在 message 里，直接给用户看
      showToast(body.message || '抢购失败，请稍后重试', 'error')
    }
  } catch (e) {
    // 网络层失败：断网、超时、后端 5xx
    const msg = e.response?.data?.message || '网络异常，请稍后重试'
    showToast(msg, 'error')
  } finally {
    buying.value = false
  }
}

</script>

<template>
  <div class="page">
    <router-link to="/" class="back">
      <span class="back-arrow">←</span> 返回商品列表
    </router-link>

    <div v-if="loading" class="empty">正在加载中…</div>

    <div v-else-if="goods" class="detail">
      <div
        class="detail-top"
        v-motion
        :initial="{ opacity: 0, y: 24 }"
        :enter="{ opacity: 1, y: 0, transition: { duration: 600 } }"
      >
        <!-- 商品主图 -->
        <div v-if="goodsImage(goods.id)" class="detail-media">
          <img :src="goodsImage(goods.id)" :alt="goods.goodsName" />
        </div>

        <div class="detail-head">
          <div class="eyebrow">LIMITED / <span class="mono">NO.{{ String(goods.id).padStart(3, '0') }}</span></div>
          <h1>{{ goods.goodsName }}</h1>
          <p class="sub">每人限购一件 · 库存实时同步</p>
        </div>
      </div>

      <section
        class="card"
        v-motion
        :initial="{ opacity: 0, y: 22 }"
        :enter="{ opacity: 1, y: 0, transition: { duration: 550, delay: 160 } }"
      >
        <div class="card-title"><span class="card-index mono">INFO</span><h2>商品信息</h2></div>

        <div class="kv">
          <div class="kv-row">
            <span>当前库存</span>
            <b :class="['pill', goods.stock > 0 ? 'ok' : 'empty']">{{ goods.stock }}</b>
          </div>
          <div class="kv-row"><span>开始时间</span><b class="mono">{{ goods.startTime }}</b></div>
          <div class="kv-row"><span>结束时间</span><b class="mono">{{ goods.endTime }}</b></div>
          <div class="kv-row">
            <span>{{ phaseLabel }}</span>
            <b :class="['mono', 'countdown', phase]">
              {{ phase === 'ended' ? '—' : countdownText }}
            </b>
          </div>
        </div>

        <button
          class="btn btn-primary btn-buy"
          :disabled="buying || goods.stock <= 0 || phase !== 'ongoing'"
          @click="handleBuy"
        >
          {{ buying
            ? '抢购中…'
            : phase === 'ended'
              ? '活动已结束'
              : phase === 'waiting'
                ? '活动未开始'
                : goods.stock <= 0 ? '已售罄' : '⚡ 立即抢购' }}
        </button>
      </section>
    </div>

    <div v-else class="empty">商品不存在</div>

    <!-- 抢购成功：居中弹窗，带订单号，需要用户确认 -->
    <transition name="fade">
      <div v-if="orderResult" class="mask" @click.self="orderResult = null">
        <div class="dialog">
          <div class="dialog-icon">✓</div>
          <h3 class="dialog-title">抢购成功</h3>
          <!-- 下单是异步落库（MQ 消费后才写订单表），弹窗此刻只拿到单号，订单可能还没进库。
               别说"订单已创建"，否则用户立刻点「我的订单」会看到空列表。 -->
          <p class="dialog-sub">订单号已生成，正在异步落库，请稍后到「我的订单」查看</p>
          <div class="dialog-no mono">{{ orderResult.orderNo }}</div>
          <div class="dialog-actions">
            <router-link to="/orders" class="btn btn-ghost dialog-btn" @click="orderResult = null">查看订单</router-link>
            <button class="btn btn-primary dialog-btn" @click="orderResult = null">知道了</button>
          </div>
        </div>
      </div>
    </transition>
  </div>
</template>

<style scoped>
.page { max-width: 780px; margin: 0 auto; padding: 64px 32px 96px; }

.back {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  font: 500 11px var(--mono);
  letter-spacing: .14em;
  text-transform: uppercase;
  color: var(--text-3);
  margin-bottom: 36px;
  transition: color .2s var(--ease);
}
.back:hover { color: var(--brand); }
.back-arrow { transition: transform .25s var(--ease); }
.back:hover .back-arrow { transform: translateX(-4px); }

/* 详情页顶部：左图右信息。图接近正方形，不裁主体 */
.detail-top {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 42px;
  align-items: center;
  padding-bottom: 30px;
  margin-bottom: 26px;
  border-bottom: 1px solid var(--line);
}

.detail-media {
  aspect-ratio: 11 / 10;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  overflow: hidden;
  background: rgba(255, 255, 255, .03);
}

.detail-media img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
  object-position: center;
}

.detail-head {
  position: relative;
  /* 分隔线移到 .detail-top 上，这里不再重复画 */
  padding: 0;
  margin-bottom: 0;
  border-bottom: none;
  overflow: hidden;
}

/* 原来的径向光晕是给整宽标题做装饰的，挪到半宽右栏后会被 overflow 裁成方块，直接去掉 */
.detail-head h1 {
  position: relative;
  margin: 22px 0 12px;
  font-size: clamp(30px, 4.6vw, 44px);
  font-weight: 700;
  line-height: 1.1;
  letter-spacing: -.035em;
}

.sub { margin: 0; font-size: 13px; line-height: 1.75; color: var(--text-2); }

.kv {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: rgba(0, 0, 0, .22);
  padding: 4px 20px;
}

.kv-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 17px 0;
  border-bottom: 1px solid rgba(255, 255, 255, .045);
  font-size: 13px;
}

.kv-row:last-child { border-bottom: none; }

.kv-row > span {
  font: 500 10px var(--mono);
  letter-spacing: .16em;
  text-transform: uppercase;
  color: var(--text-3);
}

.kv-row b { font-weight: 600; font-size: 13px; color: var(--text); }

.countdown {
  font-size: 15px;
  font-weight: 700;
  letter-spacing: .06em;
  font-variant-numeric: tabular-nums;
}
.countdown.waiting { color: var(--brand, #e6b877); }   /* 未开始：暖金 */
.countdown.ongoing { color: var(--ok, #4ecf8a); }       /* 进行中：绿色 */
.countdown.ended   { color: var(--text-3); }            /* 已结束：灰 */

.btn-buy {
  display: block;
  width: 100%;
  margin-top: 26px;
  height: 48px;
  font-size: 14px;
  letter-spacing: .04em;
}

/* 禁用态：抽掉金色 + 压暗，让「活动未开始/已结束/已售罄」一眼看出点不了 */
.btn-buy:disabled {
  opacity: .4;
  filter: grayscale(.7);
  cursor: not-allowed;
  transform: none;
}

.btn-buy:disabled:hover {
  transform: none;
  box-shadow: none;
}

.empty { color: var(--text-3); text-align: center; padding: 56px 0; font-size: 13px; }

/* ---------- 成功弹窗 ---------- */
.mask {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(4, 6, 12, .72);
  backdrop-filter: blur(6px);
}

.dialog {
  width: min(380px, 100%);
  padding: 36px 32px 28px;
  border: 1px solid rgba(78, 207, 138, .22);
  border-radius: 16px;
  background: linear-gradient(180deg, #10161c, #0b1015);
  text-align: center;
  box-shadow: 0 24px 80px rgba(0, 0, 0, .6);
}

.dialog-icon {
  width: 52px;
  height: 52px;
  margin: 0 auto 20px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: rgba(78, 207, 138, .12);
  color: var(--ok);
  font-size: 22px;
  box-shadow: 0 0 28px rgba(78, 207, 138, .22);
}

.dialog-title {
  margin: 0 0 10px;
  font-size: 20px;
  font-weight: 700;
  letter-spacing: -.02em;
}

.dialog-sub { margin: 0 0 20px; font-size: 13px; color: var(--text-2); }

.dialog-no {
  padding: 12px 14px;
  border-radius: 8px;
  background: rgba(255, 255, 255, .04);
  border: 1px solid var(--line);
  font-size: 12px;
  color: var(--text);
  word-break: break-all;
}

.dialog-actions { display: flex; gap: 10px; margin-top: 22px; }
.dialog-btn { flex: 1; height: 44px; margin-top: 0; display: inline-flex; align-items: center; justify-content: center; text-decoration: none; }

.fade-enter-active, .fade-leave-active { transition: opacity .22s var(--ease); }
.fade-enter-from, .fade-leave-to { opacity: 0; }

@media (max-width: 720px) {
  .page { padding: 40px 20px 72px; }
  .kv { padding: 4px 16px; }
  /* 手机上两栏挤不下，图在上、标题在下 */
  .detail-top { grid-template-columns: 1fr; gap: 24px; }
  .detail-head h1 { margin-top: 0; }
}
</style>
