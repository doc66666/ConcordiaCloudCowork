-- 临时状态与正文分离。一次调用合并本节点最新状态并取全局快照，不保留历史事件。
-- KEYS: members hash, expires zset, document generation (same hash slot).
local generation = redis.call('GET', KEYS[3])
if not generation or generation ~= ARGV[1] or generation == 'DELETED' or generation == 'RECOVERING' then
    return {'STALE'}
end
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local lease = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
for _, id in ipairs(redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', now)) do
    redis.call('HDEL', KEYS[1], id)
    redis.call('ZREM', KEYS[2], id)
end
for _, id in ipairs(cjson.decode(ARGV[5])) do
    redis.call('HDEL', KEYS[1], id)
    redis.call('ZREM', KEYS[2], id)
end
-- 恢复换代后，旧代次状态不能混入新的在线列表。
for _, id in ipairs(redis.call('HKEYS', KEYS[1])) do
    local state = cjson.decode(redis.call('HGET', KEYS[1], id))
    if state.generation ~= generation then
        redis.call('HDEL', KEYS[1], id)
        redis.call('ZREM', KEYS[2], id)
    end
end
for _, state in ipairs(cjson.decode(ARGV[4])) do
    if redis.call('HEXISTS', KEYS[1], state.connectionId) == 1 or redis.call('HLEN', KEYS[1]) < limit then
        redis.call('HSET', KEYS[1], state.connectionId, cjson.encode(state))
        redis.call('ZADD', KEYS[2], now + lease, state.connectionId)
    end
end
redis.call('PEXPIRE', KEYS[1], lease * 2)
redis.call('PEXPIRE', KEYS[2], lease * 2)
local result = {'OK', tostring(redis.call('HLEN', KEYS[1]))}
for _, state in ipairs(redis.call('HVALS', KEYS[1])) do table.insert(result, state) end
return result
