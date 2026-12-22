local redisTime = redis.call('TIME')
local now = redisTime[1] * 1000 + math.floor(redisTime[2] / 1000)
local requestHash = redis.call('HGET', KEYS[1], 'requestHash')

if not requestHash then
    redis.call('HSET', KEYS[1],
        'requestHash', ARGV[1],
        'status', 'RESERVED',
        'executionToken', ARGV[2],
        'startedAt', now)
    redis.call('PEXPIRE', KEYS[1], ARGV[3])
    return {'STARTED'}
end

local status = redis.call('HGET', KEYS[1], 'status')
local startedAt = tonumber(redis.call('HGET', KEYS[1], 'startedAt') or '0')
if status == 'RESERVED' and now - startedAt >= tonumber(ARGV[4]) then
    redis.call('HSET', KEYS[1],
        'requestHash', ARGV[1],
        'status', 'RESERVED',
        'executionToken', ARGV[2],
        'startedAt', now)
    redis.call('PEXPIRE', KEYS[1], ARGV[3])
    return {'STARTED'}
end

if requestHash ~= ARGV[1] then
    return {'CONFLICT'}
end

if status == 'COMPLETED' then
    return {
        'COMPLETED',
        redis.call('HGET', KEYS[1], 'responseStatus') or '',
        redis.call('HGET', KEYS[1], 'responseHeaders') or '{}',
        redis.call('HGET', KEYS[1], 'responseBody') or 'null'
    }
end

if status == 'OUTCOME_UNKNOWN' then
    return {'OUTCOME_UNKNOWN'}
end

-- Expiry is not evidence that endpoint execution did not have side effects.
-- Legacy PROCESSING records are treated conservatively during upgrades.
if now - startedAt >= tonumber(ARGV[4]) then
    redis.call('HSET', KEYS[1], 'status', 'OUTCOME_UNKNOWN')
    return {'OUTCOME_UNKNOWN'}
end

return {'PROCESSING'}
