---@diagnostic disable: undefined-global
---
--- Created by 51487
--- DateTime: 2026/9/22 15:02
---
local key = KEYS[1]
local limit = tonumber(ARGV[1])
local windowMillis = tonumber(ARGV[2])

local currentCount = redis.call('INCR', key)
local remainingMillis = redis.call('PTTL', key)

if remainingMillis < 0 then
    redis.call('PEXPIRE', key, windowMillis)
    remainingMillis = windowMillis
end

local allowed = 0

if currentCount <= limit then
    allowed = 1
end

return {allowed, currentCount, remainingMillis}
