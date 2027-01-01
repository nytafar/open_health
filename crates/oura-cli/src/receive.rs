//! `oura receive` — accepts raw ring records uploaded by the phone app and merges
//! them into the local `oura.db`, the file `oura dashboard` reads.
//!
//! The phone stays the collector and keeps its own complete database; this is a
//! second copy on a machine the user runs. Only raw bodies travel: decoding happens
//! here, so a newer decoder can be re-run over everything already received.
//!
//! Listens on loopback only. Put a TLS reverse proxy (`tailscale serve`, nginx,
//! Caddy) in front of it. Protocol: `docs/server-sync.md`.

use std::io::Read;
use std::path::Path;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use flate2::read::GzDecoder;
use oura_protocol::events::event_name;
use oura_store::storage::{decode_stored_event, Store};
use rusqlite::{params, Connection};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tiny_http::{Header, Method, Request, Response, Server};

/// The payload format this build understands.
const FORMAT_VERSION: u32 = 1;
/// Largest request after decompression.
const MAX_BODY: u64 = 32 << 20;
const MAX_RECORDS: usize = 10_000;
const MAX_EVENT_BODY: usize = 4096;
const MIN_TOKEN: usize = 32;

#[derive(Deserialize)]
struct VersionProbe {
    version: u32,
}

#[derive(Deserialize)]
struct Batch {
    #[serde(default)]
    devices: Vec<Device>,
    #[serde(default)]
    events: Vec<Event>,
    #[serde(default)]
    phone_anchors: Vec<Anchor>,
}

#[derive(Deserialize)]
struct Device {
    serial: String,
    hardware_id: Option<String>,
    firmware: Option<String>,
    api_version: Option<String>,
    mac: Option<String>,
    /// Hex.
    product_code: Option<String>,
    updated_unix: u32,
}

#[derive(Deserialize)]
struct Event {
    serial: String,
    tag: u8,
    ring_timestamp: u32,
    /// Hex.
    body: String,
    captured_unix: u32,
}

#[derive(Deserialize)]
struct Anchor {
    serial: String,
    ring_timestamp: u32,
    unix_time: u32,
    captured_unix: u32,
}

struct Reply {
    status: u16,
    body: Value,
}

impl Reply {
    fn ok(body: Value) -> Self {
        Self { status: 200, body }
    }

    fn error(status: u16, message: impl Into<String>) -> Self {
        Self { status, body: json!({ "error": message.into() }) }
    }
}

/// Run the receiver until the process is stopped.
pub fn serve(port: u16, db: &Path, token_file: &Path) -> Result<()> {
    let token = read_token(token_file)?;
    let conn = open_db(db)?;
    let server = Server::http(("127.0.0.1", port)).map_err(|e| anyhow!("binding port {port}: {e}"))?;
    println!("receiving ring records on http://127.0.0.1:{port} into {}", db.display());
    run(&server, conn, token)
}

/// Each request gets its own thread, and only storing takes turns: reading a body can wait
/// on a client whose network dropped, and that must not hold up the next request.
fn run(server: &Server, conn: Connection, token: String) -> ! {
    let shared = Arc::new((Mutex::new(conn), token));
    loop {
        let mut request = match server.recv() {
            Ok(request) => request,
            Err(e) => {
                tracing::warn!("receiving a request failed: {e}");
                std::thread::sleep(Duration::from_millis(100));
                continue;
            }
        };
        let shared = Arc::clone(&shared);
        std::thread::spawn(move || {
            let (conn, token) = &*shared;
            let reply = handle(&mut request, conn, token);
            respond(request, reply);
        });
    }
}

fn respond(request: Request, reply: Reply) {
    let json = Header::from_bytes("Content-Type", "application/json").expect("static header");
    let response = Response::from_string(reply.body.to_string())
        .with_status_code(reply.status)
        .with_header(json);
    if let Err(e) = request.respond(response) {
        // The phone re-sends an unacknowledged batch, and the insert is idempotent.
        tracing::debug!("the client left before the reply: {e}");
    }
}

/// Let the store create or migrate its own schema, then keep a plain connection to it.
fn open_db(path: &Path) -> Result<Connection> {
    drop(Store::open(path).with_context(|| format!("opening {}", path.display()))?);
    let conn = Connection::open(path)?;
    conn.busy_timeout(Duration::from_secs(5))?;
    conn.execute_batch("PRAGMA synchronous=FULL;")?;
    Ok(conn)
}

fn read_token(path: &Path) -> Result<String> {
    let token = std::fs::read_to_string(path)
        .with_context(|| format!("reading token file {}", path.display()))?
        .trim()
        .to_owned();
    if token.len() < MIN_TOKEN {
        bail!("the token in {} must be at least {MIN_TOKEN} characters", path.display());
    }
    Ok(token)
}

fn header<'a>(request: &'a Request, name: &'static str) -> Option<&'a str> {
    request.headers().iter().find(|h| h.field.equiv(name)).map(|h| h.value.as_str())
}

/// Compares digests, so the time taken says nothing about how much of the token matched.
fn authorized(header: Option<&str>, token: &str) -> bool {
    header
        .and_then(|h| h.strip_prefix("Bearer "))
        .is_some_and(|given| Sha256::digest(given.trim()) == Sha256::digest(token))
}

fn handle(request: &mut Request, conn: &Mutex<Connection>, token: &str) -> Reply {
    // A panic while storing rolled its transaction back, so the connection is still good.
    let lock = || conn.lock().unwrap_or_else(PoisonError::into_inner);
    if !authorized(header(request, "Authorization"), token) {
        return Reply::error(401, "unauthorized");
    }
    match (request.method().clone(), request.url()) {
        (Method::Get, "/v1/status") => match status(&lock()) {
            Ok(body) => Reply::ok(body),
            Err(e) => storage_error(&e),
        },
        (Method::Post, "/v1/ring-data") => {
            let gzip = header(request, "Content-Encoding").is_some_and(|v| v.eq_ignore_ascii_case("gzip"));
            let body = match read_body(request.as_reader(), gzip) {
                Ok(body) => body,
                Err(reply) => return reply,
            };
            receive(&mut lock(), &body)
        }
        _ => Reply::error(404, "not found"),
    }
}

fn storage_error(e: &anyhow::Error) -> Reply {
    tracing::error!("storage failed: {e:#}");
    Reply::error(500, "storage failed")
}

/// Read at most [`MAX_BODY`] decompressed bytes.
fn read_body(reader: impl Read, gzip: bool) -> std::result::Result<Vec<u8>, Reply> {
    let mut body = Vec::new();
    let limit = MAX_BODY + 1;
    let read = if gzip {
        GzDecoder::new(reader).take(limit).read_to_end(&mut body)
    } else {
        reader.take(limit).read_to_end(&mut body)
    };
    match read {
        Err(e) => Err(Reply::error(400, format!("unreadable body: {e}"))),
        Ok(_) if body.len() as u64 > MAX_BODY => Err(Reply::error(413, "batch too large")),
        Ok(_) => Ok(body),
    }
}

fn receive(conn: &mut Connection, body: &[u8]) -> Reply {
    // Look at the version alone first: a later format need not parse as this one.
    match serde_json::from_slice::<VersionProbe>(body) {
        Ok(probe) if probe.version == FORMAT_VERSION => {}
        Ok(probe) => {
            return Reply::error(
                400,
                format!("format version {} is not supported, expected {FORMAT_VERSION}", probe.version),
            )
        }
        Err(e) => return Reply::error(400, format!("invalid batch: {e}")),
    }
    let checked = serde_json::from_slice::<Batch>(body)
        .map_err(anyhow::Error::from)
        .and_then(CheckedBatch::new);
    let batch = match checked {
        Ok(batch) => batch,
        Err(e) => return Reply::error(400, format!("invalid batch: {e}")),
    };
    match store(conn, &batch) {
        Ok(body) => Reply::ok(body),
        Err(e) => storage_error(&e),
    }
}

/// A batch whose sizes are checked and whose hex is decoded. One bad record refuses the
/// whole batch: accepting the rest would let the phone move past the bad one.
struct CheckedBatch {
    devices: Vec<(Device, Option<Vec<u8>>)>,
    events: Vec<(Event, Vec<u8>)>,
    anchors: Vec<Anchor>,
}

impl CheckedBatch {
    fn new(batch: Batch) -> Result<Self> {
        let records = batch.devices.len() + batch.events.len() + batch.phone_anchors.len();
        if records > MAX_RECORDS {
            bail!("more than {MAX_RECORDS} records");
        }
        let serials = (batch.devices.iter().map(|d| &d.serial))
            .chain(batch.events.iter().map(|e| &e.serial))
            .chain(batch.phone_anchors.iter().map(|a| &a.serial));
        for serial in serials {
            if serial.is_empty() || serial.len() > 64 {
                bail!("bad ring serial");
            }
        }
        let events = batch
            .events
            .into_iter()
            .map(|e| {
                let body = hex::decode(&e.body).context("event body is not hex")?;
                if body.len() > MAX_EVENT_BODY {
                    bail!("event body is longer than {MAX_EVENT_BODY} bytes");
                }
                Ok((e, body))
            })
            .collect::<Result<_>>()?;
        let devices = batch
            .devices
            .into_iter()
            .map(|d| {
                let code = d.product_code.as_deref().map(hex::decode).transpose();
                Ok((d, code.context("product code is not hex")?))
            })
            .collect::<Result<_>>()?;
        Ok(Self { devices, events, anchors: batch.phone_anchors })
    }
}

/// Merge one batch in a single transaction. Rows already present are left alone, so
/// re-sending is harmless. Events keep the order they were sent in: `RingClock` walks
/// them by `(captured_unix, id)`.
fn store(conn: &mut Connection, batch: &CheckedBatch) -> Result<Value> {
    let tx = conn.transaction()?;
    let (mut events_inserted, mut anchors_inserted) = (0, 0);
    {
        let mut device = tx.prepare_cached(
            "INSERT INTO device (serial, hardware_id, firmware, api_version, mac, product_code, updated_unix)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(serial) DO UPDATE SET
               hardware_id=COALESCE(excluded.hardware_id, device.hardware_id),
               firmware=COALESCE(excluded.firmware, device.firmware),
               api_version=COALESCE(excluded.api_version, device.api_version),
               mac=COALESCE(excluded.mac, device.mac),
               product_code=COALESCE(excluded.product_code, device.product_code),
               updated_unix=excluded.updated_unix
             WHERE excluded.updated_unix > device.updated_unix",
        )?;
        for (d, code) in &batch.devices {
            device.execute(params![
                d.serial, d.hardware_id, d.firmware, d.api_version, d.mac, code, d.updated_unix
            ])?;
        }
        let mut event = tx.prepare_cached(
            "INSERT OR IGNORE INTO events
               (serial, tag, name, ring_timestamp, body, decoded_json, captured_unix)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
        )?;
        for (e, body) in &batch.events {
            events_inserted += event.execute(params![
                e.serial,
                e.tag,
                event_name(e.tag),
                e.ring_timestamp,
                body,
                decode_stored_event(e.tag, body, None),
                e.captured_unix,
            ])?;
        }
        let mut anchor = tx.prepare_cached(
            "INSERT OR IGNORE INTO phone_anchors (serial, ring_timestamp, unix_time, captured_unix)
             VALUES (?1, ?2, ?3, ?4)",
        )?;
        for a in &batch.anchors {
            anchors_inserted +=
                anchor.execute(params![a.serial, a.ring_timestamp, a.unix_time, a.captured_unix])?;
        }
    }
    tx.commit()?;
    // The dashboard watches the mtime of oura.db itself, so fold the WAL into it. A busy
    // reader only postpones that to the next batch.
    if let Err(e) = conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |_| Ok(())) {
        tracing::debug!("checkpoint postponed: {e}");
    }
    Ok(json!({
        "version": FORMAT_VERSION,
        "events_received": batch.events.len(),
        "events_inserted": events_inserted,
        "phone_anchors_received": batch.anchors.len(),
        "phone_anchors_inserted": anchors_inserted,
    }))
}

/// Record counts per ring, which the phone compares with its own.
fn status(conn: &Connection) -> Result<Value> {
    let mut rings = conn.prepare(
        "SELECT serial, SUM(events), SUM(anchors) FROM (
           SELECT serial, COUNT(*) AS events, 0 AS anchors FROM events GROUP BY serial
           UNION ALL
           SELECT serial, 0, COUNT(*) FROM phone_anchors GROUP BY serial
         ) GROUP BY serial ORDER BY serial",
    )?;
    let rings = rings
        .query_map([], |r| {
            Ok(json!({
                "serial": r.get::<_, String>(0)?,
                "events": r.get::<_, i64>(1)?,
                "phone_anchors": r.get::<_, i64>(2)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({ "version": FORMAT_VERSION, "rings": rings }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use std::net::TcpStream;

    /// The same file the Android tests encode against, so the two sides cannot drift.
    const FIXTURE: &str = include_str!("../../../docs/server-sync-example.json");
    const TOKEN: &str = "0123456789abcdef0123456789abcdef";

    struct TempDb(std::path::PathBuf);

    impl TempDb {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("oura-receive-{name}-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }

        fn open(&self) -> Connection {
            open_db(&self.0.join("oura.db")).unwrap()
        }
    }

    impl Drop for TempDb {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn count(conn: &Connection, table: &str) -> i64 {
        conn.query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r.get(0)).unwrap()
    }

    #[test]
    fn stores_the_documented_example_and_ignores_a_resend() {
        let dir = TempDb::new("example");
        let mut conn = dir.open();
        let first = receive(&mut conn, FIXTURE.as_bytes());
        assert_eq!(first.status, 200, "{}", first.body);
        assert_eq!(first.body["events_inserted"], 3);
        assert_eq!(first.body["phone_anchors_inserted"], 1);

        let again = receive(&mut conn, FIXTURE.as_bytes());
        assert_eq!(again.status, 200);
        assert_eq!(again.body["events_inserted"], 0);
        assert_eq!(again.body["phone_anchors_inserted"], 0);
        assert_eq!((count(&conn, "events"), count(&conn, "phone_anchors"), count(&conn, "device")), (3, 1, 1));
    }

    #[test]
    fn keeps_raw_bodies_and_order_and_decodes_here() {
        let dir = TempDb::new("raw");
        let mut conn = dir.open();
        receive(&mut conn, FIXTURE.as_bytes());
        let rows: Vec<(i64, i64, String, Vec<u8>, Option<String>)> = conn
            .prepare("SELECT tag, ring_timestamp, name, body, decoded_json FROM events ORDER BY id")
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        let sent: Value = serde_json::from_str(FIXTURE).unwrap();
        for (row, event) in rows.iter().zip(sent["events"].as_array().unwrap()) {
            assert_eq!(row.0, event["tag"].as_i64().unwrap());
            assert_eq!(row.1, event["ring_timestamp"].as_i64().unwrap());
            assert_eq!(row.2, event_name(row.0 as u8));
            assert_eq!(hex::encode(&row.3), event["body"].as_str().unwrap());
            assert_eq!(row.4, decode_stored_event(row.0 as u8, &row.3, None));
        }
        assert!(rows.iter().any(|r| r.4.is_some()), "the example should hold a decodable event");
    }

    #[test]
    fn one_bad_record_refuses_the_whole_batch() {
        let dir = TempDb::new("bad");
        let mut conn = dir.open();
        for (field, bad) in [("body", json!("zz")), ("serial", json!("")), ("tag", json!(256))] {
            let mut batch: Value = serde_json::from_str(FIXTURE).unwrap();
            batch["events"][2][field] = bad;
            let reply = receive(&mut conn, batch.to_string().as_bytes());
            assert_eq!(reply.status, 400, "{field}");
        }
        let truncated = receive(&mut conn, &FIXTURE.as_bytes()[..FIXTURE.len() / 2]);
        assert_eq!(truncated.status, 400);
        assert_eq!((count(&conn, "events"), count(&conn, "phone_anchors"), count(&conn, "device")), (0, 0, 0));
    }

    #[test]
    fn a_failed_insert_rolls_the_batch_back() {
        let dir = TempDb::new("rollback");
        let mut conn = dir.open();
        conn.execute_batch(
            "CREATE TRIGGER fail BEFORE INSERT ON phone_anchors BEGIN SELECT RAISE(ABORT, 'disk'); END;",
        )
        .unwrap();
        assert_eq!(receive(&mut conn, FIXTURE.as_bytes()).status, 500);
        assert_eq!(count(&conn, "events"), 0);
    }

    #[test]
    fn an_unknown_format_is_refused_even_when_it_does_not_parse_as_this_one() {
        let dir = TempDb::new("version");
        let mut conn = dir.open();
        let reply = receive(&mut conn, br#"{"version":2,"events":"elsewhere"}"#);
        assert_eq!(reply.status, 400);
        assert!(reply.body["error"].as_str().unwrap().contains("version 2"));
    }

    #[test]
    fn an_older_device_row_does_not_replace_a_newer_one() {
        let dir = TempDb::new("device");
        let mut conn = dir.open();
        let device = |firmware: &str, updated: u32| {
            json!({"version": 1, "devices": [{"serial": "S1", "firmware": firmware, "updated_unix": updated}]})
                .to_string()
        };
        receive(&mut conn, device("2.0", 200).as_bytes());
        receive(&mut conn, device("1.0", 100).as_bytes());
        let firmware: String = conn.query_row("SELECT firmware FROM device", [], |r| r.get(0)).unwrap();
        assert_eq!(firmware, "2.0");
    }

    #[test]
    fn status_counts_records_per_ring() {
        let dir = TempDb::new("status");
        let mut conn = dir.open();
        receive(&mut conn, FIXTURE.as_bytes());
        let status = status(&conn).unwrap();
        assert_eq!(status["rings"].as_array().unwrap().len(), 1);
        assert_eq!(status["rings"][0]["events"], 3);
        assert_eq!(status["rings"][0]["phone_anchors"], 1);
    }

    #[test]
    fn a_gzip_bomb_is_cut_off() {
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
        let block = vec![b' '; 1 << 20];
        for _ in 0..=(MAX_BODY >> 20) {
            gz.write_all(&block).unwrap();
        }
        let packed = gz.finish().unwrap();
        assert_eq!(read_body(&packed[..], true).err().unwrap().status, 413);
    }

    #[test]
    fn tokens_must_match_and_be_long_enough() {
        assert!(authorized(Some(&format!("Bearer {TOKEN}")), TOKEN));
        for bad in [None, Some(""), Some("Bearer "), Some(TOKEN), Some("Bearer 0123456789abcdef")] {
            assert!(!authorized(bad, TOKEN), "{bad:?}");
        }
        let dir = TempDb::new("token");
        let file = dir.0.join("token");
        std::fs::write(&file, "short\n").unwrap();
        assert!(read_token(&file).is_err());
        std::fs::write(&file, format!("{TOKEN}\n")).unwrap();
        assert_eq!(read_token(&file).unwrap(), TOKEN);
    }

    /// The real request loop on a free port, left running for the rest of the test process.
    fn start(dir: &TempDb) -> std::net::SocketAddr {
        let conn = dir.open();
        let server = Server::http("127.0.0.1:0").unwrap();
        let addr = server.server_addr().to_ip().unwrap();
        std::thread::spawn(move || run(&server, conn, TOKEN.to_owned()));
        addr
    }

    /// Through a real socket: routing, auth and gzip as the phone sends them.
    #[test]
    fn serves_over_http() {
        let dir = TempDb::new("http");
        let addr = start(&dir);
        let send = |method: &str, path: &str, token: &str, body: &[u8]| {
            let mut sock = TcpStream::connect(addr).unwrap();
            let head = format!(
                "{method} {path} HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {token}\r\n\
                 Content-Encoding: gzip\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            );
            sock.write_all(head.as_bytes()).unwrap();
            sock.write_all(body).unwrap();
            let mut reply = String::new();
            sock.read_to_string(&mut reply).unwrap();
            reply
        };
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        gz.write_all(FIXTURE.as_bytes()).unwrap();
        let packed = gz.finish().unwrap();

        assert!(send("POST", "/v1/ring-data", "wrong", &packed).starts_with("HTTP/1.1 401"));
        assert!(send("GET", "/", TOKEN, b"").starts_with("HTTP/1.1 404"));
        let stored = send("POST", "/v1/ring-data", TOKEN, &packed);
        assert!(stored.starts_with("HTTP/1.1 200") && stored.contains("\"events_inserted\":3"), "{stored}");
        assert!(send("GET", "/v1/status", TOKEN, b"").contains("\"events\":3"));
    }

    /// The network dropped halfway through an upload, with and without a valid token.
    #[test]
    fn a_stalled_client_does_not_block_the_next_one() {
        let dir = TempDb::new("stall");
        let addr = start(&dir);
        let stalled: Vec<_> = [TOKEN, "wrong"]
            .iter()
            .map(|token| {
                let mut sock = TcpStream::connect(addr).unwrap();
                let head = format!(
                    "POST /v1/ring-data HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {token}\r\n\
                     Content-Length: 5000\r\n\r\n{{"
                );
                sock.write_all(head.as_bytes()).unwrap();
                sock
            })
            .collect();
        std::thread::sleep(Duration::from_millis(200));

        let mut sock = TcpStream::connect(addr).unwrap();
        sock.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        let request = format!(
            "GET /v1/status HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {TOKEN}\r\nConnection: close\r\n\r\n"
        );
        sock.write_all(request.as_bytes()).unwrap();
        let mut reply = String::new();
        sock.read_to_string(&mut reply).expect("the next client should be answered");
        assert!(reply.starts_with("HTTP/1.1 200"), "{reply}");
        drop(stalled);
    }
}
