-- wrk 压测脚本：秒杀下单接口
-- 每个请求用不同的 userId，绕过「一人一单」拦截，压测真实下单链路
-- 用法：wrk -t2 -c100 -d30s -s wrk_seckill.lua http://127.0.0.1/api/seckill/redis

-- 每个 wrk 线程有独立的 Lua 状态，用 /dev/urandom 生成不同随机种子，避免 userId 重复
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

request = function()
    local uid = math.random(10000000, 99999999)
    local body = "userId=" .. uid .. "&goodsId=1"
    return wrk.format("POST", "/api/seckill/redis", {
        ["Content-Type"] = "application/x-www-form-urlencoded",
        ["Content-Length"] = tostring(#body)
    }, body)
end
