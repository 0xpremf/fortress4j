-- KEYS[1] = state key (hash: idx, cur, prev)
-- ARGV[1] = limit, ARGV[2] = window ms, ARGV[3] = key TTL ms (clamped to >= 2 windows)
-- ARGV[4] = time override in ms, or -1 to use the Redis server clock (tests only)
-- Returns { allowed (1/0), remaining, retryAfterMs, resetAfterMs }

local function idiv(a, b) return (a - (a % b)) / b end   -- exact integer division

local limit    = tonumber(ARGV[1])
local window   = tonumber(ARGV[2])
local ttl      = tonumber(ARGV[3])
local override = tonumber(ARGV[4])
if ttl < 2 * window then ttl = 2 * window end

local now
if override ~= nil and override >= 0 then
  now = override
else
  local t = redis.call('TIME')
  now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

-- Windows are aligned to multiples of `window`.
local idx  = idiv(now, window)
local data = redis.call('HMGET', KEYS[1], 'idx', 'cur', 'prev')
local sidx, cur, prev = tonumber(data[1]), tonumber(data[2]), tonumber(data[3])

if sidx == nil or cur == nil or prev == nil then
  cur, prev = 0, 0
elseif idx > sidx then
  if idx == sidx + 1 then prev = cur else prev = 0 end
  cur = 0
elseif idx < sidx then
  idx = sidx                                -- clock stepped back: stay in the stored window
end

local elapsed = now - idx * window
if elapsed < 0 then elapsed = 0 end

-- Everything scaled by `window`, so all values are exact integers.
local capacity = limit * window
local used     = prev * (window - elapsed) + cur * window

local allowed, retryAfter = 0, 0
if used + window <= capacity then
  allowed = 1
  cur  = cur + 1
  used = used + window
elseif cur < limit then
  -- Only prev's weight blocks us (so prev > 0): wait until it has decayed enough.
  local slack = (limit - cur - 1) * window
  retryAfter = math.max(1, (window - idiv(slack, prev)) - elapsed)
else
  -- Window is full: wait for the roll (cur becomes prev), then for that to decay.
  local slack = (limit - 1) * window
  retryAfter = (window - elapsed) + (window - idiv(slack, cur))
end

local remaining = idiv(math.max(0, capacity - used), window)

local resetAfter = 0
if cur > 0 then
  resetAfter = (window - elapsed) + window
elseif prev > 0 then
  resetAfter = window - elapsed
end

if allowed == 1 then
  redis.call('HSET', KEYS[1], 'idx', idx, 'cur', cur, 'prev', prev)
  redis.call('PEXPIRE', KEYS[1], ttl)
end

return { allowed, remaining, retryAfter, resetAfter }