# Sending ring records to your own server

Optional, off by default, Android only for now. After each ring sync the app sends the raw
records it holds to a server you run. The phone keeps its own complete database; the server
gets a second copy in the same `oura.db` schema, which `oura dashboard` can read. There is no
account and no third party, and the ring auth key never leaves the phone.

```
ring ──BLE──▶ oura.db on the phone ──HTTPS──▶ reverse proxy ──▶ oura receive ──▶ oura.db ──▶ oura dashboard
```

## Set it up

On the server:

```sh
(umask 077; openssl rand -hex 32 > receive.token)
oura --db /path/to/oura.db receive --token-file receive.token   # 127.0.0.1:8091
```

`oura receive` listens on loopback only and speaks plain HTTP, so put a TLS reverse proxy in
front: `tailscale serve`, nginx or Caddy. A path prefix is fine if the proxy strips it. With
nginx, also raise `client_max_body_size` (32m is enough).

On the phone: **Sync → your server**, enter the `https://` address and the token, then
**Save and send**. Later uploads follow each ring sync. If the server is unreachable they are
retried, and nothing is dropped, because the phone's database is the queue.

## Protocol, version 1

Every request carries `Authorization: Bearer <token>`.

**`POST /v1/ring-data`** takes one JSON batch, optionally with `Content-Encoding: gzip`:
[server-sync-example.json](server-sync-example.json). Both test suites use that file.

- `events` and `phone_anchors` are rows of the tables with those names. `body` and
  `product_code` are hex. Decoded JSON is not sent; the server decodes `body` itself.
- `phone_anchors` matter: they are the fallback that places nights on the calendar when the
  ring logged no `time_sync` of its own.
- Events are sent in the phone's `id` order and stored in that order, since `RingClock`
  reads them by `(captured_unix, id)`.
- A batch is stored completely or not at all, and `200` means it is committed. Rows already
  present are ignored, so a batch can safely be sent again.
- Limits: 10,000 records and 32 MB decompressed.

**`GET /v1/status`** returns the number of records per ring. After an upload the phone compares
it with its own. If the server has fewer, the phone sends everything once more.

| Status | Meaning | The phone |
| --- | --- | --- |
| 200 | Committed | Moves its marker |
| 400, 413 | Bad batch or unsupported version | Stops and shows the error |
| 401 | Wrong token | Stops and shows the error |
| 5xx, no answer | Temporary | Retries with backoff |
