-- Circuit breaker, step 1: "may I call this endpoint now?". The whole script is ONE atomic step in Redis.
-- That matters for the probe: when the cooldown ends, many workers ask at the same moment, and exactly one of them
-- may become the probe. If check and change were two steps, all of them would see OPEN and all would probe.
--
-- KEYS[1] = cb:{endpointId}     a hash: state, failures, openedAt, cooldownMs, probeAt
-- ARGV[1] = probe timeout in milliseconds (how long a probe may stay unanswered before another worker may probe)
--
-- Returns 0 = ALLOW (closed), 1 = PROBE (you are the one test call), 2 = REJECT (do not call)

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local state = redis.call('HGET', KEYS[1], 'state') or 'CLOSED'

if state == 'CLOSED' then
  return 0
end

if state == 'OPEN' then
  local openedAt = tonumber(redis.call('HGET', KEYS[1], 'openedAt') or '0')
  local cooldown = tonumber(redis.call('HGET', KEYS[1], 'cooldownMs') or '0')
  if now >= openedAt + cooldown then
    redis.call('HSET', KEYS[1], 'state', 'HALF_OPEN', 'probeAt', now)
    return 1
  end
  return 2
end

-- HALF_OPEN: a probe is already out. Only if it never reported back (the worker crashed) may a new one start,
-- otherwise the breaker would stay half open forever.
local probeAt = tonumber(redis.call('HGET', KEYS[1], 'probeAt') or '0')
if now >= probeAt + tonumber(ARGV[1]) then
  redis.call('HSET', KEYS[1], 'probeAt', now)
  return 1
end
return 2
