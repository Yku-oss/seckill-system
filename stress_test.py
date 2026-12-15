#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""秒杀压测脚本 —— 拿真 QPS / 响应时间 / 成功率"""

import requests
import threading
import time
import subprocess
import sys
import os
from pathlib import Path

from stress_token import get_tokens


def _load_mysql_pwd():
    """从项目根的 .env 读密码，避免把凭据写死在脚本里。"""
    p = Path(__file__).with_name(".env")
    if p.exists():
        for line in p.read_text(encoding="utf-8").splitlines():
            if line.startswith("MYSQL_ROOT_PASSWORD="):
                return line.split("=", 1)[1].strip()
    return os.environ.get("MYSQL_ROOT_PASSWORD", "")


MYSQL_PWD = _load_mysql_pwd()

URL = "http://localhost:8081/api/seckill/redis"
GOODS_ID = 1
INITIAL_STOCK = 100


def reset_stock():
    """压测前重置库存为 100"""
    cmd = [
        "docker", "exec", "seckill-mysql",
        "mysql", "-uroot", f"-p{MYSQL_PWD}", "seckill", "-e",
        f"UPDATE seckill_goods SET stock={INITIAL_STOCK}, version=0 WHERE id={GOODS_ID}; "
        f"DELETE FROM seckill_order WHERE goods_id={GOODS_ID};"
    ]
    try:
        subprocess.run(cmd, capture_output=True, timeout=10)
        # 清 Redis 库存 + 一人一单标记 + 令牌桶
        # 标记不清的话 token 池里同一批用户第二轮起全是「已抢过」，压不到库存扣减
        subprocess.run(["docker", "exec", "seckill-redis", "redis-cli",
                        "SET", f"seckill:stock:{GOODS_ID}", str(INITIAL_STOCK)],
                       capture_output=True, timeout=5)
        subprocess.run(["docker", "exec", "seckill-redis", "redis-cli",
                        "DEL", f"seckill:user:{GOODS_ID}"],
                       capture_output=True, timeout=5)
        subprocess.run(["docker", "exec", "seckill-redis", "redis-cli",
                        "DEL", "seckill:limit:all"],
                       capture_output=True, timeout=5)
        print(f"[重置] 库存={INITIAL_STOCK}，订单清空，Redis 库存/标记/令牌桶已重置")
    except Exception as e:
        print(f"[重置失败] {e}")


def stress_test(concurrency, total, tokens):
    results = []
    lock = threading.Lock()
    done = [0]

    def worker(i):
        # JWT 之后 userId 从 token 里解出，请求参数里不再传 userId。
        # 用请求序号轮换 token，模拟不同用户，避免全被「一人一单」挡在门外。
        try:
            token = tokens[i % len(tokens)]
            start = time.time()
            resp = requests.post(
                URL, data={"goodsId": GOODS_ID},
                headers={"Authorization": f"Bearer {token}"}, timeout=15)
            elapsed = time.time() - start
            code = resp.status_code
            # 尝试解析业务 code
            try:
                body = resp.json()
                biz_code = body.get("code", code)
            except:
                biz_code = code
        except Exception as e:
            code, biz_code, elapsed = -1, -1, 0
        with lock:
            results.append((code, biz_code, elapsed))
            done[0] += 1

    threads = []
    t0 = time.time()
    for i in range(total):
        while len(threads) - done[0] >= concurrency:
            time.sleep(0.002)
        t = threading.Thread(target=worker, args=(i,))
        threads.append(t)
        t.start()
    for t in threads:
        t.join(timeout=20)
    total_time = time.time() - t0

    # 统计
    success = sum(1 for _, b, _ in results if b == 200)
    sold_out = sum(1 for _, b, _ in results if b == 400)
    limited = sum(1 for _, b, _ in results if b == 429)
    errors = sum(1 for c, _, _ in results if c == -1)
    latencies = [e for _, _, e in results if e > 0]
    qps = total / total_time if total_time > 0 else 0
    avg_lat = statistics.mean(latencies) * 1000 if latencies else 0
    p95_lat = statistics.quantiles(latencies, n=20)[18] * 1000 if len(latencies) >= 20 else 0

    print(f"\n{'='*60}")
    print(f"并发={concurrency}  总请求={total}")
    print(f"  成功下单: {success}")
    print(f"  已售罄:   {sold_out}")
    print(f"  被限流:   {limited} (429)")
    print(f"  异常:     {errors}")
    print(f"  总耗时:   {total_time:.2f}s")
    print(f"  QPS:      {qps:.1f}")
    print(f"  平均响应: {avg_lat:.1f}ms")
    print(f"  P95响应:  {p95_lat:.1f}ms")
    print(f"{'='*60}")
    return qps, avg_lat, p95_lat


if __name__ == "__main__":
    import statistics

    # 检查后端
    try:
        r = requests.get("http://localhost:8081/api/seckill/goods", timeout=5)
        print(f"[环境] 后端可达，HTTP {r.status_code}")
    except:
        print("[错误] 后端 8081 不可达，请先启动后端！")
        sys.exit(1)

    # 压测级别
    levels = [
        (100, 100),
        (500, 500),
        (1000, 1000),
        (2000, 2000),
    ]

    # 一次性准备足额 token：每个请求轮换一个，模拟不同用户绕过一人一单。
    # 取最大 total，保证四轮压测都够用；缓存命中时几乎瞬时返回。
    tokens = get_tokens(max(total for _, total in levels))
    print(f"\n🚀 秒杀压测开始（库存=100，已备 {len(tokens)} 个用户 token）\n")

    for conc, total in levels:
        reset_stock()
        time.sleep(1)
        stress_test(conc, total, tokens)
        time.sleep(2)

    print("\n✅ 压测完成。把上面的 QPS / P95 / 成功率写进简历。")