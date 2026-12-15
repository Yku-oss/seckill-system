import requests, threading, time, statistics, sys, os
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

def run(conc, total, tokens):
    results = []
    lock = threading.Lock()
    done = [0]

    def worker(i):
        # 用请求序号轮换 token：userId 从 token 解出，不再走请求参数
        try:
            token = tokens[i % len(tokens)]
            s = time.time()
            r = requests.post(URL, data={"goodsId": 1},
                              headers={"Authorization": f"Bearer {token}"}, timeout=10)
            e = time.time() - s
            try:
                b = r.json().get("code", r.status_code)
            except:
                b = r.status_code
            c = r.status_code
        except:
            c, b, e = -1, -1, 0
        with lock:
            results.append((c, b, e))
            done[0] += 1

    ts = []
    t0 = time.time()
    for i in range(total):
        while len(ts) - done[0] >= conc:
            time.sleep(0.003)
        t = threading.Thread(target=worker, args=(i,))
        ts.append(t)
        t.start()
    for t in ts:
        t.join(timeout=15)
    tt = time.time() - t0

    ok = sum(1 for _, b, _ in results if b == 200)
    so = sum(1 for _, b, _ in results if b == 400)
    lm = sum(1 for _, b, _ in results if b == 429)
    er = sum(1 for c, _, _ in results if c == -1)
    lats = [e for _, _, e in results if e > 0]
    qps = total / tt if tt > 0 else 0
    avg = statistics.mean(lats) * 1000 if lats else 0
    p95 = statistics.quantiles(lats, n=20)[18] * 1000 if len(lats) >= 20 else 0
    print(f"conc={conc} total={total} ok={ok} soldout={so} limit={lm} err={er} time={tt:.2f}s QPS={qps:.1f} avg={avg:.1f}ms p95={p95:.1f}ms")
    sys.stdout.flush()

# 重置库存 + 一人一单标记 + 令牌桶
import subprocess
def reset():
    subprocess.run(["docker", "exec", "seckill-mysql", "mysql", "-uroot", f"-p{MYSQL_PWD}", "seckill", "-e",
        "UPDATE seckill_goods SET stock=100, version=0 WHERE id=1; DELETE FROM seckill_order WHERE goods_id=1;"],
        capture_output=True, timeout=10)
    # 一人一单标记必须清：token 池用户固定，不清则第二轮全部「已抢过」，测不到库存链路
    subprocess.run(["docker", "exec", "seckill-redis", "redis-cli", "DEL", "seckill:user:1"],
        capture_output=True, timeout=5)
    subprocess.run(["docker", "exec", "seckill-redis", "redis-cli", "SET", "seckill:stock:1", "100"],
        capture_output=True, timeout=5)
    subprocess.run(["docker", "exec", "seckill-redis", "redis-cli", "DEL", "seckill:limit:all"],
        capture_output=True, timeout=5)
    print("stock reset to 100")
    sys.stdout.flush()

reset()

# 四轮压测最多 2000 请求，一次备足 token 轮换使用
tokens = get_tokens(2000)
print(f"prepared {len(tokens)} user tokens")
sys.stdout.flush()

run(100, 100, tokens)
time.sleep(2)

reset()

run(500, 500, tokens)
time.sleep(2)

reset()

run(1000, 1000, tokens)
time.sleep(2)

reset()

run(2000, 2000, tokens)

print("\nDONE")