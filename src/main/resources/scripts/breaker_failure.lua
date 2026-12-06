-- Circuit breaker, step 2a: a call to the endpoint failed. One atomic step.
--
-- KEYS[1] = cb:{endpointId}
-- ARGV[1] = failure threshold (consecutive failures that open the breaker)
-- ARGV[2] = first cooldown in milliseconds
-- ARGV[3] = longest cooldown in milliseconds
-- ARGV[4] = time to live of the key in milliseconds (an endpoint nobody calls any more cleans itself up)
--
-- Returns the state after this failure: CLOSED, OPEN

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local state = redis.call('HGET', KEYS[1], 'state') or 'CLOSED'

if state == 'CLOSED' then
  local failures = redis.call('HINCRBY', KEYS[1], 'failures', 1)
  if failures >= tonumber(ARGV[1]) then
    redis.call('HSET', KEYS[1], 'state', 'OPEN', 'openedAt', now, 'cooldownMs', ARGV[2])
  end
elseif state == 'HALF_OPEN' then
  -- The probe failed: open again and wait twice as long, up to the limit.
  local cooldown = tonumber(redis.call('HGET', KEYS[1], 'cooldownMs') or ARGV[2]) * 2
  if cooldown > tonumber(ARGV[3]) then
    cooldown = tonumber(ARGV[3])
  end
  redis.call('HSET', KEYS[1], 'state', 'OPEN', 'openedAt', now, 'cooldownMs', cooldown)
end
-- OPEN: this is the late result of a call that started before the breaker opened. Nothing changes.

redis.call('PEXPIRE', KEYS[1], ARGV[4])
return redis.call('HGET', KEYS[1], 'state') or 'CLOSED'
