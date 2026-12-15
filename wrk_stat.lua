-- wrk 压测脚本：统计业务返回码分布（200成功 / 400售罄 / 429限流）
-- JWT 上线后每个请求要带 token；前置：python stress_token.py 2000
-- 用法：wrk -t2 -c100 -d10s -s wrk_stat.lua http://127.0.0.1

local tokens = {}
local f = io.open("stress_tokens.txt", "r")
if not f then
    error("找不到 stress_tokens.txt，请先运行：python stress_token.py 2000")
end
for line in f:lines() do
    local t = line:match("^%s*(.-)%s*$")
    if t ~= "" then tokens[#tokens + 1] = t end
end
f:close()
if #tokens == 0 then error("stress_tokens.txt 是空的") end

local cursor = 0
local stats = { c200 = 0, c400 = 0, c429 = 0, other = 0 }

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

response = function(status, headers, body)
    local c = body:match('"code":(-?%d+)')
    if c == "200" then
        stats.c200 = stats.c200 + 1
    elseif c == "400" then
        stats.c400 = stats.c400 + 1
    elseif c == "429" then
        stats.c429 = stats.c429 + 1
    else
        stats.other = stats.other + 1
    end
end

done = function(summary, latency, requests)
    print(string.format("BUSINESS code200=%d code400=%d code429=%d other=%d",
        stats.c200, stats.c400, stats.c429, stats.other))
end
