-- soak-churn.lua
-- One request per connection (the server closes after each, since soak.sh sends Connection: close), paced so the run
-- opens about the same number of connections every second. soak.sh sets CHURN_DELAY_MS from --churn-rate.

local pause = tonumber(os.getenv("CHURN_DELAY_MS") or "0")

request = function()
  return wrk.format("GET", "/hello", { ["Connection"] = "close" })
end

if pause > 0 then
  delay = function()
    return pause
  end
end
