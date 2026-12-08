-- All keys share the document hash slot. Redis time avoids application clock skew.
-- KEYS agent STRING, focused humans ZSET, generation. ARGV action, owner:token, mode.
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local action, identity, mode = ARGV[1], ARGV[2], ARGV[3]
local agent = redis.call('GET', KEYS[1])
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
if action == 'release' then
    if agent == identity then redis.call('DEL', KEYS[1]) end
    redis.call('ZREM', KEYS[2], identity)
    return {'OK', tostring(now)}
end
if redis.call('GET', KEYS[3]) == 'DELETED' then return {'DOCUMENT_NOT_ACCESSIBLE'} end
local human = redis.call('ZSCORE', KEYS[2], identity)
if action == 'check' then
    if agent ~= identity then return {'FILE_EDIT_LEASE_LOST'} end
    return {'AGENT', tostring(now + redis.call('PTTL', KEYS[1]))}
end
if action == 'renew' then
    if agent == identity then mode = 'AGENT'
    elseif human then mode = 'HUMAN'
    else return {'FILE_EDIT_LEASE_LOST'} end
elseif action ~= 'acquire' then return {'INTERNAL_ERROR'} end
if mode == 'AGENT' then
    if (agent and agent ~= identity) or redis.call('ZCARD', KEYS[2]) > 0 then return {'FILE_EDIT_BUSY'} end
    redis.call('SET', KEYS[1], identity, 'PX', 30000)
elseif mode == 'HUMAN' then
    if agent then return {'FILE_EDIT_BUSY'} end
    redis.call('ZADD', KEYS[2], now + 30000, identity)
    redis.call('PEXPIRE', KEYS[2], 45000)
else return {'INTERNAL_ERROR'} end
return {mode, tostring(now + 30000)}
