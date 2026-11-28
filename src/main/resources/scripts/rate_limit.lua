-- Sliding window log rate limiter. Redis runs the whole script as ONE atomic step,
-- so two servers can never both see "99 of 100 used" and both let a request through.
--
-- KEYS[1] = rl:{tenantId}      a sorted set: score = request time (ms), member = unique request id
-- ARGV[1] = window length in milliseconds
-- ARGV[2] = limit (max requests per window)
-- ARGV[3] = unique id for THIS request (two requests in the same millisecond must not overwrite each other)
--
-- Returns { allowed (1 or 0), remaining, retryAfterMs }

local window = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])

-- 1. One clock for everyone: Redis' own time, not the clock of whichever server called us.
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

-- 2. Forget requests that have left the window.
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)

-- 3. Count what is left inside the window.
local count = redis.call('ZCARD', KEYS[1])

-- 4a. Room left: record this request and allow it.
if count < limit then
  redis.call('ZADD', KEYS[1], now, ARGV[3])
  redis.call('PEXPIRE', KEYS[1], window)      -- a tenant that goes quiet cleans itself up
  return { 1, limit - count - 1, 0 }
end

-- 4b. Full: the next slot opens when the OLDEST request leaves the window.
local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
local retryAfter = window
if oldest[2] then
  retryAfter = tonumber(oldest[2]) + window - now
end
if retryAfter < 1 then
  retryAfter = 1
end
return { 0, 0, retryAfter }
