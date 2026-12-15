"""
压测专用：批量注册/登录测试用户，产出 token 池。

为什么要这一步：
  JWT 上线后 /api/seckill/redis 的 userId 从 token 里解出（不再读请求参数），
  脚本没法靠「换个 userId」绕过一人一单。要压到真实的库存扣减链路，
  就得准备一批不同用户，每个用户带自己的 token 轮换着发请求。

用法：
  from stress_token import get_tokens
  tokens = get_tokens(200)          # Python 压测脚本里直接调用

  python stress_token.py 500        # 命令行：导出 stress_tokens.txt 给 wrk Lua 用

token 缓存在 .stress_tokens.json（已 gitignore）。JWT 有效期 2 小时，
缓存 100 分钟内直接复用，避免每次压测都重做一轮 BCrypt 注册/登录。
过期后重新登录一批（用户名已存在会注册失败，忽略即可，不影响登录）。
"""
import json
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests

BASE = "http://localhost:8081"
USER_API = f"{BASE}/api/user"
USERNAME_PREFIX = "stress"
PASSWORD = "Stress@12345"          # 至少 8 位，UserService.register 的校验要求
CACHE = Path(__file__).with_name(".stress_tokens.json")
CACHE_TTL = 100 * 60               # 秒；比 JWT 的 2 小时短，留 20 分钟余量
MAX_WORKERS = 32                   # 并发注册/登录；BCrypt 较慢，别设太大拖垮本机


def _register(username):
    """注册一个测试用户；已存在返回 400，忽略即可（登录那步会兜住）。"""
    try:
        requests.post(f"{USER_API}/register", json={
            "username": username,
            "password": PASSWORD,
            "email": None,          # 唯一键，留空避免撞车
            "phone": None,
        }, timeout=10)
    except requests.RequestException:
        pass   # 注册失败不致命，登录时会暴露问题


def _login(username):
    """登录并返回 token；失败返回 None，由调用方过滤。"""
    try:
        r = requests.post(f"{USER_API}/login", json={
            "username": username,
            "password": PASSWORD,
        }, timeout=10)
        body = r.json()
        if body.get("code") == 200 and isinstance(body.get("data"), str):
            return body["data"]
    except (requests.RequestException, ValueError):
        pass
    return None


def _build(n):
    """并发注册 + 登录 n 个用户，写缓存，返回 token 列表。"""
    names = [f"{USERNAME_PREFIX}_{i:05d}" for i in range(1, n + 1)]
    with ThreadPoolExecutor(max_workers=MAX_WORKERS) as ex:
        list(ex.map(_register, names))
    with ThreadPoolExecutor(max_workers=MAX_WORKERS) as ex:
        tokens = list(ex.map(_login, names))
    tokens = [t for t in tokens if t]
    if not tokens:
        raise RuntimeError(
            f"一个 token 都没拿到，请确认后端 {BASE} 已启动、注册/登录接口可用")
    CACHE.write_text(
        json.dumps({"created_at": time.time(), "tokens": tokens}),
        encoding="utf-8",
    )
    return tokens


def get_tokens(n):
    """取至少 n 个可用 token；缓存有效且够用就直接复用，否则重建一批。"""
    cached = []
    if CACHE.exists():
        try:
            data = json.loads(CACHE.read_text(encoding="utf-8"))
            fresh = time.time() - data.get("created_at", 0) < CACHE_TTL
            if fresh and isinstance(data.get("tokens"), list):
                cached = data["tokens"]
        except (ValueError, OSError):
            pass
    if len(cached) >= n:
        return cached[:n]
    # 不够就重建（数量取需求与旧缓存的较大者，避免缩池）
    tokens = _build(max(n, len(cached)))
    if len(tokens) < n:
        # 有人登录失败时按现有 token 循环补齐，保证调用方按索引取不会越界；
        # 代价是少数用户重复，可能多几个「已抢过」，不影响 QPS 量级。
        print(f"[token] 警告：只拿到 {len(tokens)}/{n} 个 token，已循环补齐",
              file=sys.stderr)
        tokens = (tokens * ((n // len(tokens)) + 1))[:n]
    return tokens[:n]


if __name__ == "__main__":
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 500
    tokens = get_tokens(n)
    out = Path(__file__).with_name("stress_tokens.txt")
    out.write_text("\n".join(tokens), encoding="utf-8")
    print(f"[token] 已导出 {len(tokens)} 个 token 到 {out.name}")
    print(f"[token] wrk 用法：wrk -t2 -c100 -d30s -s wrk_seckill.lua http://127.0.0.1/api/seckill/redis")
