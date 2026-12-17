local PATH = "/api/films/customer/search"
local METADATA = "cinemastar.film_query_cache"
local TTL_SECONDS = 20
local MAX_ENTRIES = 32
local MAX_REQUEST_BYTES = 8192
local MAX_RESPONSE_BYTES = 131072

-- Envoy keeps a separate Lua environment for each worker.
local entries = {}

local function is_json(content_type)
    local value = string.lower(content_type or "")
    return value == "application/json" or value:match("^application/json%s*;") ~= nil
end

local function request_key(headers, payload)
    local parts = {
        PATH,
        headers:get(":scheme") or "",
        headers:get(":authority") or "",
        headers:get("accept") or "",
        headers:get("accept-language") or "",
        headers:get("origin") or "",
        headers:get("content-type") or "",
        payload
    }
    for index, value in ipairs(parts) do
        if index < #parts and #value > 512 then
            return nil
        end
        parts[index] = #value .. ":" .. value
    end
    return table.concat(parts)
end

local function store(key, content_type, payload, now)
    local count = 0
    local oldest_key, oldest_expiry
    for existing_key, entry in pairs(entries) do
        if entry.expires_at <= now then
            entries[existing_key] = nil
        else
            count = count + 1
            if not oldest_expiry or entry.expires_at < oldest_expiry then
                oldest_key, oldest_expiry = existing_key, entry.expires_at
            end
        end
    end
    if not entries[key] and count >= MAX_ENTRIES then
        entries[oldest_key] = nil
    end
    entries[key] = { content_type = content_type, payload = payload, expires_at = now + TTL_SECONDS }
end

function envoy_on_request(handle)
    local headers = handle:headers()
    -- ext_authz has already authenticated the caller and supplied the customer's scope.
    if headers:get(":method") ~= "QUERY" or headers:get(":path") ~= PATH
        or headers:get("x-user-role") ~= "CUSTOMER" or not headers:get("x-user-id")
        or not is_json(headers:get("content-type")) or headers:get("content-encoding")
        or headers:get("cache-control") or headers:get("pragma") or headers:get("range")
        or headers:get("if-match") or headers:get("if-none-match")
        or headers:get("if-modified-since") or headers:get("if-unmodified-since") then
        return
    end

    local size = tonumber(headers:get("content-length") or "")
    if size and size > MAX_REQUEST_BYTES then
        return
    end
    local body = handle:body()
    if not body or body:length() == 0 or body:length() > MAX_REQUEST_BYTES then
        return
    end
    local key = request_key(handle:headers(), body:getBytes(0, body:length()))
    if not key then
        return
    end

    local entry = entries[key]
    if entry and entry.expires_at > os.time() then
        handle:respond({
            [":status"] = "200",
            ["content-type"] = entry.content_type,
            ["cache-control"] = "private, no-store",
            ["x-film-query-cache"] = "HIT"
        }, entry.payload)
        return
    end
    handle:streamInfo():dynamicMetadata():set(METADATA, "key", key)
end

function envoy_on_response(handle)
    local metadata = handle:streamInfo():dynamicMetadata():get(METADATA)
    if not metadata or not metadata.key then
        return
    end
    local headers = handle:headers()
    local content_type = headers:get("content-type")
    -- Only store the catalog's regular JSON response. Honor upstream cache and variation policies.
    if headers:get(":status") ~= "200" or not is_json(content_type)
        or headers:get("cache-control") or headers:get("pragma") or headers:get("expires")
        or headers:get("age") or headers:get("vary") or headers:get("set-cookie")
        or headers:get("content-encoding") then
        return
    end
    local size = tonumber(headers:get("content-length") or "")
    if size and size > MAX_RESPONSE_BYTES then
        return
    end
    local body = handle:body()
    if not body or body:length() == 0 or body:length() > MAX_RESPONSE_BYTES then
        return
    end
    store(metadata.key, content_type, body:getBytes(0, body:length()), os.time())
    handle:headers():replace("x-film-query-cache", "MISS")
end
