-- wrk 压测脚本：秒杀下单接口
-- JWT 上线后 userId 从 token 解出，不再走请求参数。
-- 每个请求轮换一个 token，模拟不同用户绕过「一人一单」，压真实下单链路。
-- 前置：先跑 `python stress_token.py 2000` 生成 stress_tokens.txt。
-- 用法：wrk -t2 -c100 -d30s -s wrk_seckill.lua http://127.0.0.1/api/seckill/redis

-- 每个 wrk 线程独立加载 token 列表；轮换下标按线程各自计数
local tokens = {}
local f = io.open("stress_tokens.txt", "r")
if not f then
    error("找不到 stress_tokens.txt，请先运行：python stress_token.py 2000")
end
for line in f:lines() do
    local t = line:match("^%s*(.-)%s*$")   -- 去首尾空白
    if t ~= "" then tokens[#tokens + 1] = t end
end
f:close()
if #tokens == 0 then error("stress_tokens.txt 是空的") end

local cursor = 0

request = function()
    cursor = cursor + 1
    local token = tokens[((cursor - 1) % #tokens) + 1]
    local body = "goodsId=1"
    return wrk.format("POST", "/api/seckill/redis", {
        ["Content-Type"] = "application/x-www-form-urlencoded",
        ["Content-Length"] = tostring(#body),
        ["Authorization"] = "Bearer " .. token
    }, body)
end
