# Metrics and logs

Two things, each for what it is good at:

| | Metrics | Logs |
| --- | --- | --- |
| Where | `GET /metrics` on the health port (8081, or `HEALTH_PORT`) | standard output |
| Format | Prometheus text, or OpenMetrics when asked for | text, or one JSON object per line |
| Good for | totals, curves, alerts, months of history | one event in detail: who, where, how much |
| Never in it | users, titles, messages: each value is a series kept for months | what people say, at `INFO` level |

Keep the port private: it says which servers the bot is in. At `DEBUG`, the voice plugin logs what people say, so leave
production at `INFO` before sending its logs anywhere.

## Settings

```yaml
# config.yml
metrics:
  enabled: true
  jvm: true              # memory, garbage collection, threads
  disabled_plugins: []   # e.g. [ music-plugin ]
```

`LOG_FORMAT=JSON` in the environment switches standard output to JSON. The file in `logs/` stays readable.

```json
{"time":"2026-12-20T02:00:00Z","level":"info","logger":"ai-audio-plugin","thread":"...","msg":"Voice reply billed","event":"voice_reply_billed","guild":"123","user":"456","cost_dollars":0.0042}
```

## Collecting

```yaml
# Prometheus
scrape_configs:
  - job_name: fluxcord
    static_configs:
      - targets: ["fluxcord:8081"]
```

Everything starts with `fluxcord_`, then the plugin: `fluxcord_music_...`, `fluxcord_ai_audio_...`.

| Metric | Labels |
| --- | --- |
| `fluxcord_build_info`, `fluxcord_plugin_info` | version; plugin, version, state |
| `fluxcord_discord_connected`, `fluxcord_discord_gateway_ping_seconds` | |
| `fluxcord_guild_info`, `fluxcord_voice_channel_info` | the names behind the ids |
| `fluxcord_guild_members`, `fluxcord_voice_connected` | guild |
| `fluxcord_commands_total` | command, guild, outcome (`success`, `error`, `refused`) |
| `fluxcord_command_duration_seconds` | command |
| `fluxcord_music_tracks_started_total`, `fluxcord_music_tracks_failed_total` | guild, source |
| `fluxcord_music_playing`, `fluxcord_music_queue_size` | guild |
| `fluxcord_ai_audio_cost_dollars_total`, `..._replies_total`, `..._sessions_total` | guild, channel, model |
| `fluxcord_ai_audio_tokens_total` | guild, channel, model, kind |
| `fluxcord_ai_audio_errors_total` | model, reason (`no_credit`, `rate_limit`, `refused`, `connection`, `other`) |
| `fluxcord_ai_audio_compactions_total` | guild, model |
| `fluxcord_ai_audio_first_words_seconds`, `..._session_duration_seconds` | model |
| `fluxcord_ai_audio_transcriptions_total`, `..._transcription_seconds` | guild, outcome; none |

## Queries for a dashboard

```promql
# Dollars over the last day, by server name
sum by (name) (
  sum by (guild) (increase(fluxcord_ai_audio_cost_dollars_total[1d]))
  * on (guild) group_left (name) fluxcord_guild_info
)

# Alert: no credit left
increase(fluxcord_ai_audio_errors_total{reason="no_credit"}[5m]) > 0

# 95 % of answers start within
histogram_quantile(0.95, sum by (le) (rate(fluxcord_ai_audio_first_words_seconds_bucket[1h])))
```

```logql
# Dollars over the last day, by person
sum by (user_name) (
  sum_over_time({app="fluxcord"} | json | event="voice_reply_billed" | unwrap cost_dollars [1d])
)
```

The cost is an estimate, computed from the prices in the plugin's configuration. `increase` misses the very first value
of a new series, so a total over a short period can be slightly low.

## From a plugin

```java
MetricCounter sold = getMetrics().counter("tickets_total", "Tickets sold", "guild");
sold.increment(guild.getId());

// Read when somebody looks: best for what the plugin already knows
getMetrics().gauge("open_tickets", "Tickets waiting", reading ->
        tickets.forEach((guild, list) -> reading.set(list.size(), guild)), "guild");

// The detail goes to the log, as fields
logger.atInfo().addKeyValue("guild", guild.getId()).addKeyValue("user", user.getId()).log("Ticket sold");
```

The core adds the prefix, removes everything with the plugin, and gives metrics that do nothing when they are switched
off. Nothing throws: a mistake is logged once. One metric may have at most 5,000 combinations of labels.
