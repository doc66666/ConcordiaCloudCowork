-- 文档更新日志追加：校验 -> 恢复未完成的元数据写入 -> 去重 -> XADD -> 登记元数据。
-- 脚本结果是 RECEIVED，只有后台 PG 提交水位才允许浏览器清理 outbox。
-- Lua 隔离并发执行，但命令失败不会回滚之前的写入，所以以 Stream 为更新事实源。
--
-- KEYS[1] 文档 updates Stream；显式 ID 为 serverSeq .. '-0'
-- KEYS[2] 文档 head（最后完成登记的 serverSeq，十进制字符串）
-- KEYS[3] 文档 dedup Hash
-- KEYS[4] 文档恢复代次；ARGV[5] 连接初始化时取得的代次。
-- 三个 key 必须使用相同的文档 hash tag，禁止设置 TTL 或自动裁剪未归档更新。
-- 调用前需完成存储初始化：新文档 head='0'；历史文档按 PG 归档水位恢复 head/Stream。
-- head 缺失不自动视为新文档，避免丢失 Redis 状态后从 1 重新编号。
--
-- ARGV[1] clientInstanceId（Java 规范化后的 lowercase UUID）
-- ARGV[2] clientSeq（Java 校验过的正整数十进制字符串）
-- ARGV[3] payload 的 SHA-256（Java 计算的 64 字符 lowercase hex）
-- ARGV[4] 原始 payload bytes，Java 必须使用 byte[] 序列化，不能按 UTF-8 转换正文。
--
-- dedup 的 field：clientInstanceId .. ':' .. clientSeq
-- dedup 的 value：serverSeq .. ':' .. payloadSha256
--
-- 返回数组：
-- {'APPENDED', serverSeq} 更新已追加且元数据登记完成；尚不代表 AOF 确认/PG 归档完成
-- {'DUPLICATE', 原serverSeq} 同一身份、相同内容，不再写入
-- {'CONFLICT', 原serverSeq} 同一身份、不同内容，拒绝请求
-- {'INVALID_ARGUMENT'} 调用参数错误，零写入
-- {'CORRUPT'} key 类型、编号或元数据不一致，禁止继续追加
-- {'RECOVERY_REQUIRED'} 尚未初始化或需从归档恢复，禁止盲目创建新日志
-- {'SEQUENCE_EXHAUSTED'} serverSeq 达到 Java signed-long 上限，零新追加
-- {'WRITE_FAILED'} 写入结果可能部分完成；不能 ACK，应以原身份/原内容重试

local MAX_SEQ = '9223372036854775807'
local MAX_PAYLOAD_BYTES = 1024 * 1024

local function valid_seq(value, allow_zero)
    if type(value) ~= 'string' then return false end
    if allow_zero and value == '0' then return true end
    if not string.match(value, '^[1-9]%d*$') then return false end
    return #value < #MAX_SEQ or (#value == #MAX_SEQ and value <= MAX_SEQ)
end

local function valid_uuid(value)
    if type(value) ~= 'string' or #value ~= 36 then return false end
    if string.sub(value, 9, 9) ~= '-' or string.sub(value, 14, 14) ~= '-'
        or string.sub(value, 19, 19) ~= '-' or string.sub(value, 24, 24) ~= '-' then return false end
    local compact = string.gsub(value, '-', '')
    return #compact == 32 and string.match(compact, '^[0-9a-f]+$') ~= nil
        and compact ~= string.rep('0', 32)
end

local function valid_hash(value)
    return type(value) == 'string' and #value == 64 and string.match(value, '^[0-9a-f]+$') ~= nil
end

local function seq_greater(left, right)
    return #left > #right or (#left == #right and left > right)
end

local function next_seq(value)
    if value == MAX_SEQ then return nil end
    -- 只对单个数字做加法，整个 long 始终为字符串，避免 tonumber/INCR 返回值的 double 精度问题。
    local digits, carry = {}, 1
    for index = #value, 1, -1 do
        local digit = string.byte(value, index) - 48 + carry
        if digit == 10 then digit, carry = 0, 1 else carry = 0 end
        digits[index] = string.char(48 + digit)
    end
    if carry == 1 then table.insert(digits, 1, '1') end
    return table.concat(digits)
end

local function field_value(fields, name)
    for index = 1, #fields, 2 do
        if fields[index] == name then return fields[index + 1] end
    end
    return nil
end

local function failed(result)
    return type(result) == 'table' and result.err ~= nil
end

if #KEYS ~= 5 or #ARGV ~= 7 or KEYS[1] == KEYS[2] or KEYS[1] == KEYS[3] or KEYS[2] == KEYS[3]
    or not valid_uuid(ARGV[1]) or not valid_seq(ARGV[2], false) or not valid_hash(ARGV[3])
    or #ARGV[4] == 0 or #ARGV[4] > MAX_PAYLOAD_BYTES then
    return {'INVALID_ARGUMENT'}
end

local generation = redis.call('GET', KEYS[4])
if generation == 'DELETED' then return {'DOCUMENT_DELETED'} end
if generation ~= ARGV[5] then return {'GENERATION_CHANGED'} end

-- 任何写入前检查三种 key 的类型，避免 XADD 后才发现 HSET/SET 使用了错误类型。
local stream_type = redis.call('TYPE', KEYS[1]).ok
local head_type = redis.call('TYPE', KEYS[2]).ok
local dedup_type = redis.call('TYPE', KEYS[3]).ok
if (stream_type ~= 'none' and stream_type ~= 'stream')
    or (head_type ~= 'none' and head_type ~= 'string')
    or (dedup_type ~= 'none' and dedup_type ~= 'hash') then
    return {'CORRUPT'}
end

local head = redis.call('GET', KEYS[2])
if not head then return {'RECOVERY_REQUIRED'} end
if not valid_seq(head, true) then return {'CORRUPT'} end

local last_seq = '0'
if stream_type == 'stream' then
    local info = redis.call('XINFO', 'STREAM', KEYS[1])
    local last_id = field_value(info, 'last-generated-id')
    if not last_id then return {'CORRUPT'} end
    local id_seq, id_suffix = string.match(last_id, '^(%d+)%-(%d+)$')
    if id_suffix ~= '0' or not valid_seq(id_seq, true) then return {'CORRUPT'} end
    last_seq = id_seq
elseif head ~= '0' then
    -- head>0 而 Stream 消失，不能当作普通新文档接着写；需恢复到归档的可靠基线。
    return {'RECOVERY_REQUIRED'}
end

local function register_metadata(seq, client, client_seq, hash)
    local identity = client .. ':' .. client_seq
    local value = seq .. ':' .. hash
    local existing = redis.call('HGET', KEYS[3], identity)
    if existing and existing ~= value then return 'CORRUPT' end
    local result = redis.pcall('HSET', KEYS[3], identity, value)
    if failed(result) then return 'WRITE_FAILED' end
    result = redis.pcall('SET', KEYS[2], seq)
    if failed(result) then return 'WRITE_FAILED' end
    return nil
end

if last_seq ~= head then
    -- 正常执行只允许有一条已 XADD、但尚未登记完成的尾记录。
    -- 每次调用都先修复它，期间不追加第二条；恢复只读取最后一条，不扫描历史日志。
    if last_seq ~= next_seq(head) then return {'CORRUPT'} end
    local tail = redis.call('XREVRANGE', KEYS[1], '+', '-', 'COUNT', 1)
    if #tail ~= 1 or tail[1][1] ~= last_seq .. '-0' then return {'RECOVERY_REQUIRED'} end
    local fields = tail[1][2]
    local client = field_value(fields, 'clientInstanceId')
    local client_seq = field_value(fields, 'clientSeq')
    local hash = field_value(fields, 'payloadSha256')
    local payload = field_value(fields, 'payload')
    if field_value(fields, 'serverSeq') ~= last_seq or not valid_uuid(client)
        or not valid_seq(client_seq, false) or not valid_hash(hash)
        or type(payload) ~= 'string' or #payload == 0 or #payload > MAX_PAYLOAD_BYTES then
        return {'CORRUPT'}
    end
    local failure = register_metadata(last_seq, client, client_seq, hash)
    if failure then return {failure} end
    head = last_seq
end

local client_key = ARGV[1] .. ':' .. ARGV[2]
local existing = redis.call('HGET', KEYS[3], client_key)
if existing then
    local original_seq, original_hash = string.match(existing, '^([1-9]%d*):([0-9a-f]+)$')
    if not valid_seq(original_seq, false) or not valid_hash(original_hash) or seq_greater(original_seq, head) then
        return {'CORRUPT'}
    end
    if original_hash == ARGV[3] then return {'DUPLICATE', original_seq} end
    return {'CONFLICT', original_seq}
end

-- The same atomic operation enforces exclusivity and compare-and-set.
-- Dedup precedes this check so an already committed update remains identifiable.
local agent = redis.call('GET', KEYS[5])
if ARGV[6] ~= '' and agent ~= ARGV[6] then return {'FILE_EDIT_LEASE_LOST'} end
if agent and agent ~= ARGV[6] then return {'FILE_EDIT_BUSY'} end
if ARGV[7] ~= '' and head ~= ARGV[7] then return {'DOCUMENT_VERSION_CONFLICT'} end
local allocated = next_seq(head)
if not allocated then return {'SEQUENCE_EXHAUSTED'} end

-- 先写实际更新，绝不先 INCR/SET head。XADD 失败时不会提前消耗编号。
-- 不设置 MAXLEN/MINID：未归档日志必须保留，裁剪由归档提交后的独立流程负责。
local result = redis.pcall('XADD', KEYS[1], allocated .. '-0',
    'serverSeq', allocated,
    'clientInstanceId', ARGV[1],
    'clientSeq', ARGV[2],
    'payloadSha256', ARGV[3],
    'payload', ARGV[4])
if failed(result) then return {'WRITE_FAILED'} end
local failure = register_metadata(allocated, ARGV[1], ARGV[2], ARGV[3])
if failure then return {failure} end
return {'APPENDED', allocated}
