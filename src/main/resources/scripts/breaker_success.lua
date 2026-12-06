-- Circuit breaker, step 2b: a call to the endpoint worked. One atomic step.
--
-- KEYS[1] = cb:{endpointId}
--
-- Returns the state after this success: CLOSED, OPEN

local state = redis.call('HGET', KEYS[1], 'state') or 'CLOSED'

if state == 'OPEN' then
  -- The late result of a call that started before the breaker opened. The cooldown still has to run.
  return 'OPEN'
end

-- CLOSED: the run of failures is broken, so it must start from zero again.
-- HALF_OPEN: the probe worked, so the breaker closes and forgets the doubled cooldown.
-- Deleting the key does both, and leaves nothing behind for a healthy endpoint.
redis.call('DEL', KEYS[1])
return 'CLOSED'
