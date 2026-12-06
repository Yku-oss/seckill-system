-- wrk 压测脚本：统计业务返回码分布（200成功 / 400售罄 / 429限流）
-- 用法：wrk -t2 -c100 -d10s -s wrk_stat.lua http://127.0.0.1

local seedfile = io.open("/dev/urandom", "rb")
if seedfile then
    local s = seedfile:read(8)
    seedfile:close()
    local seed = 0
    for i = 1, 8 do
        seed = seed * 256 + string.byte(s, i)
    end
    math.randomseed(seed % 1000000000)
else
    math.randomseed(os.time())
end

local stats = { c200 = 0, c400 = 0, c429 = 0, other = 0 }

request = function()
    local uid = math.random(10000000, 99999999)
    local body = "userId=" .. uid .. "&goodsId=1"
    return wrk.format("POST", "/api/seckill/redis", {
        ["Content-Type"] = "application/x-www-form-urlencoded",
        ["Content-Length"] = tostring(#body)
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
