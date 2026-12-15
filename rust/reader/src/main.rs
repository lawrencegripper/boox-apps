mod assets;
mod hub;
mod lint;
mod trace;
mod todocli;
mod tracecli;

use anyhow::{Context, Result, bail};
use axum::body::Bytes;
use axum::extract::DefaultBodyLimit;
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::IntoResponse;
use hub::{Hub, Req, Via, finish_request, log, request_span};
use serde_json::{Value, json};
use std::io::{BufRead, Read, Write};
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tracing::Instrument;

const USAGE: &str = "reader serve | stop | open <doc.md> [--force] | push <doc.md> [--thread N] [--force] | lint <doc.md> | reply <N> \"text\" | settle <doc> | unsettle <doc> | delete <doc> | status | trace [trace_id|#N|doc] [--all] | logs [-f] [--since 10m] [--grep text] | todo ls|add|done|undo|move|due|show|rm | pair | devices | revoke <name|id> | id";
const APP_DIR: &str = "/sdcard/Android/data/xyz.gripdev.reader/files";

fn state_dir() -> PathBuf {
    std::env::var("READER_STATE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from(std::env::var("HOME").unwrap_or_default()).join(".cache/reader"))
}

fn port() -> u16 {
    std::env::var("READER_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(8787)
}

/// The terminal pane that owns docs pushed from here, which READER_DELIVER later receives as its first argument.
fn pane() -> String {
    ["READER_PANE", "REX_BLOCK", "TMUX_PANE"]
        .iter()
        .find_map(|k| std::env::var(k).ok().filter(|v| !v.is_empty()))
        .unwrap_or_default()
}

/// The tablet's token, pushed to it by `reader pair`. The CLI itself authenticates by owning the socket.
fn token() -> String {
    std::fs::read_to_string(state_dir().join("token"))
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

fn socket_path() -> PathBuf {
    state_dir().join("hub.sock")
}

/// Minimal HTTP/1.1 client for the local hub, over its Unix socket.
fn api(method: &str, path: &str, body: Option<&Value>) -> Result<(u16, Value)> {
    let mut s = UnixStream::connect(socket_path())?;
    s.set_read_timeout(Some(Duration::from_secs(60)))?;
    let b = body.map(|v| v.to_string()).unwrap_or_default();
    write!(
        s,
        "{method} {path} HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{b}",
        b.len()
    )?;
    let mut raw = Vec::new();
    s.read_to_end(&mut raw)?;
    let text = String::from_utf8_lossy(&raw);
    let (head, body) = text.split_once("\r\n\r\n").context("bad http response")?;
    let status: u16 = head
        .split_whitespace()
        .nth(1)
        .and_then(|c| c.parse().ok())
        .context("bad status line")?;
    Ok((status, serde_json::from_str(body).unwrap_or(Value::Null)))
}

fn api_ok(method: &str, path: &str, body: Option<&Value>) -> Result<Value> {
    let (code, v) = api(method, path, body)?;
    if !(200..300).contains(&code) {
        bail!("{method} {path} -> {code} {v}");
    }
    Ok(v)
}

fn up() -> bool {
    socket_path().exists() && matches!(api("GET", "/docs", None), Ok((200, _)))
}

fn ensure() -> Result<()> {
    if up() {
        return Ok(());
    }
    let dir = state_dir();
    std::fs::create_dir_all(&dir)?;
    let log = std::fs::OpenOptions::new().create(true).append(true).open(dir.join("hub.log"))?;
    use std::os::unix::process::CommandExt;
    let child = std::process::Command::new(std::env::current_exe()?)
        .arg("run")
        .stdin(std::process::Stdio::null())
        .stdout(log.try_clone()?)
        .stderr(log)
        .process_group(0)
        .spawn()?;
    std::fs::write(dir.join("hub.pid"), child.id().to_string())?;
    for _ in 0..40 {
        if up() {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(250));
    }
    bail!("hub did not start, see {}", dir.join("hub.log").display())
}

/// Prints findings to stderr for the calling session; true when an error should block the push.
fn run_lint(src: &std::path::Path, md: &str) -> bool {
    let findings = lint::lint(md, src.parent().unwrap_or(std::path::Path::new(".")));
    let shown = src.display().to_string();
    for f in &findings {
        eprintln!("{}", f.render(&shown));
    }
    findings.iter().any(|f| f.severity == lint::Severity::Error)
}

fn lint_cmd(args: &[String]) -> Result<()> {
    let file = args.first().context(USAGE)?;
    let src = std::path::absolute(file)?;
    let md = std::fs::read_to_string(&src).with_context(|| format!("no such file {file}"))?;
    if run_lint(&src, &md) {
        std::process::exit(1);
    }
    Ok(())
}

fn push(open: bool, args: &[String]) -> Result<()> {
    let file = args.first().context(USAGE)?;
    anyhow::ensure!(std::path::Path::new(file).is_file(), "no such file {file}");
    let src = std::path::absolute(file)?;
    hub::validate_src(&src.to_string_lossy()).map_err(anyhow::Error::msg)?;
    let md = std::fs::read_to_string(&src)?;
    let force = args.iter().any(|a| a == "--force");
    if run_lint(&src, &md) && !force {
        eprintln!("not sent: fix the errors above, or pass --force to send anyway");
        std::process::exit(2);
    }
    let (md, warnings) = assets::inline_images(&md, src.parent().unwrap_or(std::path::Path::new(".")))?;
    for w in warnings {
        eprintln!("image not shipped: {w}");
    }
    let mut body = json!({"src": src.to_string_lossy(), "md": md, "pane": pane(), "open": open});
    if let Some(n) = args.iter().position(|a| a == "--thread").and_then(|k| args.get(k + 1)) {
        body["thread"] = json!(n);
    }
    ensure()?;
    println!("{}", api_ok("POST", "/doc", Some(&body))?);
    Ok(())
}

fn status() -> Result<()> {
    ensure()?;
    for d in api_ok("GET", "/docs", None)?["docs"].as_array().cloned().unwrap_or_default() {
        println!(
            "{}{}  v{}  {} threads ({} open)  {}",
            d["id"].as_str().unwrap_or(""),
            if d["settled"].as_bool().unwrap_or(false) {
                " [settled]"
            } else {
                ""
            },
            d["version"],
            d["threads"],
            d["open_threads"],
            d["title"].as_str().unwrap_or("")
        );
    }
    let t = api_ok("GET", "/threads", None)?;
    let labels = t["labels"].clone();
    if let Some(ths) = t["threads"].as_object() {
        for th in ths.values() {
            let id = th["id"].as_str().unwrap_or("");
            let msgs: Vec<String> = th["msgs"]
                .as_array()
                .cloned()
                .unwrap_or_default()
                .iter()
                .map(|m| {
                    format!(
                        "{}: {}",
                        m["author"].as_str().unwrap_or(""),
                        m["text"]
                            .as_str()
                            .or(m["kind"].as_str())
                            .unwrap_or("")
                            .split_whitespace()
                            .collect::<Vec<_>>()
                            .join(" ")
                    )
                })
                .collect();
            println!(
                "#{}  [{}]  {}: {}",
                labels[id].as_str().unwrap_or("?"),
                th["status"].as_str().unwrap_or(""),
                th["doc"].as_str().unwrap_or(""),
                msgs.join(" | ")
            );
        }
    }
    if let Some(q) = t["undelivered"].as_object().filter(|q| !q.is_empty()) {
        for (doc, prompts) in q {
            let n = prompts.as_array().map(|a| a.len()).unwrap_or(0);
            println!("{n} prompt(s) for {doc} waiting for its session (retried every 30 s)");
        }
    }
    Ok(())
}

fn adb(args: &[&str]) -> Result<String> {
    let out = std::process::Command::new("adb").args(args).output()?;
    if !out.status.success() {
        bail!("adb {} failed: {}", args.join(" "), String::from_utf8_lossy(&out.stderr).trim());
    }
    Ok(String::from_utf8_lossy(&out.stdout).trim().to_string())
}

fn hub_relay() -> Option<String> {
    let v: Value = serde_json::from_str(&std::fs::read_to_string(state_dir().join("hub-addr.json")).ok()?).ok()?;
    v["relay"].as_str().map(String::from)
}

fn hub_key_id() -> Result<String> {
    Ok(reader_core::load_or_create_key(&state_dir().join("iroh.key"))?.public().to_string())
}

fn pair() -> Result<()> {
    ensure()?;
    let model = adb(&["shell", "getprop", "ro.product.model"]).context("no tablet on adb: plug it in and allow USB debugging")?;
    let tmp = std::env::temp_dir().join(format!("reader-node-id-{}", std::process::id()));
    if adb(&["pull", &format!("{APP_DIR}/node_id"), &tmp.to_string_lossy()]).is_err() {
        bail!("the tablet has no key yet: open the Reader app on it, then run reader pair again");
    }
    let id_str = std::fs::read_to_string(&tmp)?.trim().to_string();
    let _ = std::fs::remove_file(&tmp);
    let id = reader_core::parse_id(&id_str)?;
    print!("Tablet {model} wants to pair. Code {}. Pair? [y/N] ", reader_core::fingerprint(&id));
    std::io::stdout().flush()?;
    let mut answer = String::new();
    std::io::stdin().lock().read_line(&mut answer)?;
    if !matches!(answer.trim(), "y" | "Y" | "yes") {
        println!("not paired");
        return Ok(());
    }
    api_ok("POST", "/devices", Some(&json!({"name": model, "id": id_str})))?;
    let host = std::process::Command::new("hostname")
        .arg("-s")
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default();
    let peer = json!({"hub": hub_key_id()?, "relay": hub_relay(), "token": token(), "name": host});
    let peer_tmp = std::env::temp_dir().join(format!("reader-peer-{}", std::process::id()));
    hub::write_private(&peer_tmp, &peer.to_string())?;
    let pushed = adb(&["push", &peer_tmp.to_string_lossy(), &format!("{APP_DIR}/peer")]);
    let _ = std::fs::remove_file(&peer_tmp);
    pushed?;
    println!("Paired {model}");
    Ok(())
}

fn ago(t: i64) -> String {
    if t == 0 {
        return "never".into();
    }
    match hub::now() - t {
        s if s < 60 => format!("{s}s ago"),
        s if s < 3600 => format!("{}m ago", s / 60),
        s if s < 86400 => format!("{}h ago", s / 3600),
        s => format!("{}d ago", s / 86400),
    }
}

fn devices() -> Result<()> {
    ensure()?;
    let list = api_ok("GET", "/devices", None)?["devices"].as_array().cloned().unwrap_or_default();
    if list.is_empty() {
        println!("no paired devices");
    }
    for d in list {
        let id = d["id"].as_str().unwrap_or("");
        let fp = reader_core::parse_id(id)
            .map(|i| reader_core::fingerprint(&i))
            .unwrap_or_else(|_| "?".into());
        println!(
            "{}  {}  last seen {}",
            d["name"].as_str().unwrap_or(""),
            fp,
            ago(d["last_seen"].as_i64().unwrap_or(0))
        );
    }
    Ok(())
}

fn stop() -> Result<()> {
    let pid_file = state_dir().join("hub.pid");
    if let Ok(pid) = std::fs::read_to_string(&pid_file) {
        let _ = std::process::Command::new("kill").arg(pid.trim()).status();
        let _ = std::fs::remove_file(pid_file);
    }
    println!("stopped");
    Ok(())
}

/// Test client: talk to a hub over iroh as the key in <keyfile>.
async fn debug_call(args: &[String]) -> Result<()> {
    let key_path = PathBuf::from(
        args.first()
            .context("debug-call <keyfile> --id | <keyfile> <hub-id> <METHOD> <path> [body] [--token T]")?,
    );
    let key = reader_core::load_or_create_key(&key_path)?;
    if args.get(1).map(String::as_str) == Some("--id") {
        println!("{}", key.public());
        return Ok(());
    }
    let hub_id = reader_core::parse_id(args.get(1).context("hub id")?)?;
    let method = args.get(2).context("method")?.clone();
    let path = args.get(3).context("path")?.clone();
    let mut body = None;
    let mut tok = token();
    let mut i = 4;
    while i < args.len() {
        if args[i] == "--token" {
            tok = args.get(i + 1).cloned().unwrap_or_default();
            i += 2;
        } else {
            body = Some(args[i].clone());
            i += 1;
        }
    }
    let ep = reader_core::bind(key, false).await?;
    let mut addr = reader_core::iroh::EndpointAddr::new(hub_id);
    if let Some(r) = hub_relay().and_then(|r| r.parse().ok()) {
        addr = addr.with_relay_url(r);
    }
    let mut last = None;
    let mut conn = None;
    for _ in 0..3 {
        match tokio::time::timeout(Duration::from_secs(20), ep.connect(addr.clone(), reader_core::ALPN)).await {
            Ok(Ok(c)) => {
                conn = Some(c);
                break;
            }
            Ok(Err(e)) => last = Some(e.to_string()),
            Err(_) => last = Some("connect timed out".into()),
        }
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
    let conn = conn.with_context(|| last.unwrap_or_default())?;
    match reader_core::call(
        &conn,
        &reader_core::Request {
            method,
            path,
            token: tok,
            body,
            traceparent: None,
        },
    )
    .await
    {
        Ok(r) => println!("{} {}", r.status, r.body),
        Err(e) => println!("ERR {e}"),
    }
    conn.close(0u32.into(), b"bye");
    ep.close().await;
    Ok(())
}

#[derive(Clone)]
struct Ctx {
    hub: Arc<Hub>,
    via: Via,
}

async fn http_fallback(
    axum::extract::State(Ctx { hub, via }): axum::extract::State<Ctx>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    body: Bytes,
) -> impl IntoResponse {
    let target = uri
        .path_and_query()
        .map(|p| p.as_str().to_string())
        .unwrap_or_else(|| uri.path().to_string());
    let ctype = headers
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_string();
    let token = headers
        .get("x-reader-token")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    let hv = |k: &str| headers.get(k).and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
    let transport = if via == Via::Socket { "local" } else { "usb" };
    let span = request_span(method.as_str(), &target, transport, &hv("traceparent"), "");
    let (code, v) = hub
        .dispatch(Req {
            method: method.as_str(),
            target: &target,
            has_origin: headers.contains_key("origin"),
            token: &token,
            json_body: ctype == "application/json",
            body: Some(&body),
            via,
        })
        .instrument(span.clone())
        .await;
    finish_request(&span, code, &v);
    (
        StatusCode::from_u16(code).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR),
        [("content-type", "application/json")],
        v.to_string(),
    )
}

async fn run() -> Result<()> {
    let dir = state_dir();
    trace::init(&dir);
    let hub = Hub::load(&dir)?;
    let port = port();
    hub.resume_forwards();
    hub.resume_todo_reads();
    tokio::spawn(hub.clone().retry_undelivered());
    tokio::spawn(hub.clone().flush_loop());
    {
        let hub = hub.clone();
        tokio::spawn(async move {
            use tokio::signal::unix::{SignalKind, signal};
            let (Ok(mut term), Ok(mut int)) = (signal(SignalKind::terminate()), signal(SignalKind::interrupt())) else {
                return;
            };
            tokio::select! { _ = term.recv() => {}, _ = int.recv() => {} }
            hub.flush();
            std::process::exit(0);
        });
    }
    if std::env::var("READER_NO_ADB").as_deref() != Ok("1") {
        tokio::spawn(Hub::keep_adb_reverse(port));
    }
    let ep = reader_core::bind(hub.secret_key(), true).await?;
    log(&format!(
        "reader hub on 127.0.0.1:{port}, iroh {}, state {}",
        ep.id(),
        dir.display()
    ));
    {
        let ep = ep.clone();
        let dir = dir.clone();
        tokio::spawn(async move {
            // clients dial with the relay URL so they don't depend on DNS address lookup
            ep.online().await;
            let relay = ep.addr().relay_urls().next().map(|r| r.to_string());
            let _ = std::fs::write(
                dir.join("hub-addr.json"),
                json!({"id": ep.id().to_string(), "relay": relay}).to_string(),
            );
            log(&format!("iroh online, relay {}", relay.unwrap_or_default()));
        });
    }
    let ih = hub.clone();
    tokio::spawn(async move {
        while let Some(incoming) = ep.accept().await {
            let ih = ih.clone();
            tokio::spawn(async move {
                let Ok(conn) = incoming.await else { return };
                let peer = conn.remote_id();
                // unpaired peers are dropped before any frame is read
                if !ih.device_allowed(&peer) {
                    conn.close(reader_core::CLOSE_NOT_PAIRED.into(), b"not paired");
                    return;
                }
                let sid = conn.stable_id();
                ih.track(peer, conn.clone());
                let h = ih.clone();
                reader_core::serve(conn, move |p, req| h.clone().iroh_request(p, req)).await;
                ih.untrack(peer, sid);
            });
        }
    });
    let router = |via| {
        axum::Router::new()
            .fallback(http_fallback)
            .layer(DefaultBodyLimit::max(16 * 1024 * 1024))
            .with_state(Ctx { hub: hub.clone(), via })
    };
    let sock = dir.join("hub.sock");
    let _ = std::fs::remove_file(&sock);
    let unix = tokio::net::UnixListener::bind(&sock)?;
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&sock, std::fs::Permissions::from_mode(0o600))?;
    }
    let local = router(Via::Socket);
    tokio::spawn(async move {
        if let Err(e) = axum::serve(unix, local).await {
            log(&format!("unix socket server stopped: {e}"));
        }
    });
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", port)).await?;
    axum::serve(listener, router(Via::Loopback)).await?;
    Ok(())
}

fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let cmd = args.first().map(String::as_str).unwrap_or("");
    let rest = &args[args.len().min(1)..];
    match cmd {
        "run" => tokio::runtime::Runtime::new()?.block_on(run()),
        "serve" => {
            ensure()?;
            println!(
                "hub up on http://127.0.0.1:{} (log {})",
                port(),
                state_dir().join("hub.log").display()
            );
            Ok(())
        }
        "stop" => stop(),
        "open" => push(true, rest),
        "push" => push(false, rest),
        "lint" => lint_cmd(rest),
        "reply" => {
            let (n, text) = (rest.first().context(USAGE)?, rest.get(1).context(USAGE)?);
            ensure()?;
            println!("{}", api_ok("POST", "/reply", Some(&json!({"thread": n, "text": text})))?);
            Ok(())
        }
        "settle" | "unsettle" => {
            let id = rest.first().context(USAGE)?;
            ensure()?;
            api_ok("POST", "/docs/settle", Some(&json!({"id": id, "settled": cmd == "settle"})))?;
            println!("{} {id}", if cmd == "settle" { "settled" } else { "moved to inbox" });
            Ok(())
        }
        "delete" => {
            let id = rest.first().context(USAGE)?;
            ensure()?;
            api_ok("POST", "/docs/delete", Some(&json!({"id": id})))?;
            println!("deleted {id} and its threads");
            Ok(())
        }
        "status" => status(),
        "todo" => todocli::todo(rest),
        "trace" => tracecli::trace(&trace::file_path(&state_dir()), rest),
        "logs" => tracecli::logs(&trace::file_path(&state_dir()), rest),
        "pair" => pair(),
        "devices" => devices(),
        "revoke" => {
            let r = rest.first().context(USAGE)?;
            ensure()?;
            let v = api_ok("POST", "/devices/revoke", Some(&json!({"ref": r})))?;
            println!(
                "revoked {} and rotated the token; re-pair other devices with reader pair",
                v["removed"].as_str().unwrap_or(r)
            );
            Ok(())
        }
        "id" => {
            if rest.first().map(String::as_str) == Some("--addr") {
                println!("{}", json!({"id": hub_key_id()?, "relay": hub_relay()}));
            } else {
                println!("{}", hub_key_id()?);
            }
            Ok(())
        }
        "debug-call" => tokio::runtime::Runtime::new()?.block_on(debug_call(rest)),
        _ => {
            eprintln!("{USAGE}");
            std::process::exit(1);
        }
    }
}
