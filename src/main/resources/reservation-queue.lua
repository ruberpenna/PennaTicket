-- Redis 5에서도 TIME을 사용한 쓰기를 복제할 수 있도록 명령 단위로 복제한다.
redis.replicate_commands()
local waiting, heartbeat, sequence, active, busy, owner, seat = unpack(KEYS)
local action, member, capacity, admission, timeout, request = unpack(ARGV)
-- 미입장자는 순번과 만료 정리를 건드리지 않고 즉시 반환한다.
if action == 'claim' and not redis.call('ZSCORE', active, member) then return 0 end
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
local ttl = math.max(tonumber(admission), tonumber(timeout)) + 1000

redis.call('ZREMRANGEBYSCORE', active, '-inf', now)
redis.call('ZREMRANGEBYSCORE', busy, '-inf', now)
local function remove(id)
    redis.call('ZREM', waiting, id)
    redis.call('ZREM', heartbeat, id)
end

-- 대량 이탈 시 한 번의 호출로 Redis가 오래 멈추지 않게 정리량을 제한한다.
for _, id in ipairs(redis.call('ZRANGEBYSCORE', heartbeat, '-inf', now, 'LIMIT', 0, 256)) do
    remove(id)
end
if tonumber(redis.call('ZSCORE', heartbeat, member) or '0') <= now then
    remove(member)
end
if action == 'release' then
    redis.call('ZREM', busy, request)
    if redis.call('GET', owner) == request then redis.call('DEL', owner) end
    if redis.call('GET', seat) == request then redis.call('DEL', seat) end
elseif action == 'leave' then
    remove(member)
    redis.call('ZREM', active, member)
elseif action == 'join' and not redis.call('GET', owner) and not redis.call('ZSCORE', active, member)
        and not redis.call('ZSCORE', waiting, member) then
    redis.call('ZADD', waiting, redis.call('INCR', sequence), member)
end
if (action == 'join' or action == 'status') and redis.call('ZSCORE', waiting, member) then
    redis.call('ZADD', heartbeat, now + timeout, member)
end

local result = 0
if action == 'claim' and redis.call('ZREM', active, member) == 1 then
    if redis.call('SET', seat, request, 'NX', 'PX', admission) then
        redis.call('ZADD', busy, now + admission, request)
        redis.call('PSETEX', owner, admission, request)
        result = 1
    else
        result = 2
    end
end
local free = capacity - redis.call('ZCARD', active) - redis.call('ZCARD', busy)
if free > 0 then
    for _, id in ipairs(redis.call('ZRANGE', waiting, 0, math.min(free, 256) - 1)) do
        if tonumber(redis.call('ZSCORE', heartbeat, id) or '0') > now then
            redis.call('ZADD', active, now + admission, id)
        end
        remove(id)
    end
end

if action == 'join' or action == 'status' then
    local untilMs = redis.call('ZSCORE', active, member)
    local rank = redis.call('ZRANK', waiting, member)
    -- 음수는 입장 잔여 시간, 양수는 대기 순번, 0은 미등록
    if untilMs then result = now - untilMs elseif rank then result = rank + 1 end
end
for i = 1, 5 do redis.call('PEXPIRE', KEYS[i], ttl) end
return result
