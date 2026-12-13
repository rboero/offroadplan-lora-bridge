# OffroadPlan LoRa Bridge: IPC specification (v1)

This file is dedicated to the public domain under CC0 1.0. It describes our own message format. The bridge
(GPL-3.0) and OffroadPlan (closed) both implement it independently and share no code.

## Transport

- The bridge exports one service, `com.offroadplan.lorabridge.BridgeService`. The client binds to it and talks through
  a `Messenger`.
- Every message is `what = 1` with a Bundle holding `"v"` (int, 1 today) and `"json"` (UTF-8 JSON, at most 64 KB).
- Not broadcasts. The trip key must never travel in one.
- Each side checks the other's signing certificate (SHA-256 written in its own source) and `Message.sendingUid` on every
  message. The bridge sends nothing until a valid `hello` arrives, then sends `status` and its buffer, oldest first, to
  that message's `replyTo`. Anything else from a caller it does not trust is answered `error not_allowed`.
- Unknown fields are ignored. A higher `v` than the receiver knows is answered `error unsupported_version`.
- Times are epoch milliseconds, coordinates decimal degrees. `request_id` is any string the sender picks; answers echo
  it. `node_num` is the radio id as a number.

## Client to bridge

| `type` | Fields | Answer |
|---|---|---|
| `hello` | `app_version` | `status`, then the buffer |
| `scan` | `request_id` | `found` {`request_id`, `devices`: [{`handle`, `label`, `rssi`}]} |
| `identify` | `request_id`, `handle` | `identified` {`request_id`, `node_num`, `radio_name`, `tag`, `model`, `firmware`} |
| `set_names` | `request_id`, `node_num`, `radio_name` (<= 39 bytes), `tag` (<= 4 chars) | `done` {`request_id`, `ok`, `error`?} |
| `prepare` | `request_id`, `node_num`, `region`, `modem_preset`, `channel` {`name`, `psk` (base64, 32 bytes), `position_precision`}, `position` {`smart_min_interval_s`, `smart_min_distance_m`, `interval_s`}, `canned` (5 texts), `names` {`radio_name`, `tag`} or null, `own_node` | `prepared` {`request_id`, `node_num`, `ok`, `error`?} |
| `clear` | `request_id`, `node_num` | `cleared` {`request_id`, `node_num`, `ok`, `pending`, `error`?} |
| `send_text` | `request_id`, `text` | `sent` {`request_id`, `ok`, `error`?} |
| `stop` | none | the bridge sends what it buffered, drops the node, ends its foreground service |

`send_text.text` is exactly one of `All OK`, `Flat tire`, `Stuck`, `Need help`, `SOS`, `Needs attention`, or
`Resolved: <label> (!a1b2c3d4)` (label at most 30 bytes). Anything else is `error bad_request`.

## Bridge to client

| `type` | Fields |
|---|---|
| `status` | `bridge_version`, `connected`, `node_num`?, `region`?, `modem_preset`?, `channel_name`?, `battery_pct`?, `firmware`?, `checks` {`region_ok`, `preset_ok`, `channel_ok`} |
| `position` | `channel`, `dedupe_key`, `node_num`, `lat`, `lng`, `t`, `heard_t`, `speed_mps`?, `hops`? |
| `node` | `channel`, `node_num`, `radio_name`, `tag`, `model` |
| `telemetry` | `channel`, `node_num`, `t`, `battery_pct`?, `airtime_pct`?, `channel_busy_pct`? |
| `text` | `channel`, `dedupe_key`, `node_num`, `text`, `heard_t` |
| `error` | `request_id`?, `code` |

`error.code` is one of `region_needs_confirm`, `node_not_found`, `not_bonded`, `wrong_node`, `pairing_failed`,
`write_failed`, `not_connected`, `not_allowed`, `bad_request`, `unsupported_version`.

- `position`, `node`, `telemetry` and `text` carry only what the node received on channel 0, the trip channel.
- `channel` is the trip channel name the node had when it heard the event, so a client can file buffered events under
  the right trip.
- A position without the node's own GPS time is not sent.
- `dedupe_key` is opaque, and equal on every phone that heard the same transmission.
- `not_bonded` / `wrong_node`: the bridge refuses to write the key over an unencrypted link, or to a node whose radio id
  is not `node_num`.
- Region confirmation: on `region_needs_confirm` the client opens the bridge's main screen (launcher intent, no data);
  the user confirms there, and the client sends `prepare` again.
- The bridge buffers up to 2,000 events while no client is bound.

## Examples

```json
{"type":"hello","app_version":"0.28.130"}
{"type":"send_text","request_id":"r7","text":"Needs attention"}
{"type":"position","channel":"ORPk3Xa9Q1","dedupe_key":"d41d8cd9","node_num":2712847316,"lat":24.7136,"lng":46.6753,"t":1765612800000,"heard_t":1765612801200,"speed_mps":12.5,"hops":1}
{"type":"error","request_id":"r9","code":"region_needs_confirm"}
```
