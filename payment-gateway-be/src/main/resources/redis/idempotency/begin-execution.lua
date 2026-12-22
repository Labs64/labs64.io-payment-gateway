local status = redis.call('HGET', KEYS[1], 'status')
if status ~= 'RESERVED'
    or redis.call('HGET', KEYS[1], 'requestHash') ~= ARGV[1]
    or redis.call('HGET', KEYS[1], 'executionToken') ~= ARGV[2] then
    return 0
end
local redisTime = redis.call('TIME')
local now = redisTime[1] * 1000 + math.floor(redisTime[2] / 1000)
redis.call('HSET', KEYS[1], 'status', 'EXECUTING', 'startedAt', now)
return 1
