#!lua
-- Creates the session unless its key exists.
-- KEYS[1] the session hash
-- ARGV[1] created (epoch micros), ARGV[2] expires (epoch micros, or '' for none), ARGV[3] metadata JSON,
-- ARGV[4] the native TTL deadline (epoch millis), or '' for none
-- Returns 1 when created, 0 when the session already exists.
if redis.call('EXISTS', KEYS[1]) == 1 then
	return 0
end
redis.call('HSET', KEYS[1], 'created', ARGV[1], 'metadata', ARGV[3], 'version', 0, 'next', 0)
if ARGV[2] ~= '' then
	redis.call('HSET', KEYS[1], 'expires', ARGV[2])
end
-- The crash backstop, as in save.lua; a deadline already past is skipped
if ARGV[4] ~= '' then
	local now = redis.call('TIME')
	if tonumber(ARGV[4]) > tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then
		redis.call('PEXPIREAT', KEYS[1], ARGV[4])
	end
end
return 1
