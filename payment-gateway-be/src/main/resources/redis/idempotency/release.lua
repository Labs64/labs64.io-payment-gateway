-- Release only this request's unfinished record. Never delete another owner
-- or an already completed response.
if redis.call('HGET', KEYS[1], 'status') == 'PROCESSING'
    and redis.call('HGET', KEYS[1], 'requestHash') == ARGV[1]
    and redis.call('HGET', KEYS[1], 'executionToken') == ARGV[2] then
    return redis.call('DEL', KEYS[1])
end
return 0
