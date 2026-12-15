//! Spans from the hub and the tablet, written as JSONL and optionally exported over OTLP/HTTP JSON.
use serde_json::{Map, Value, json};
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{Instant, SystemTime, UNIX_EPOCH};
use tracing::field::{Field, Visit};
use tracing::span::{Attributes, Id, Record};
use tracing::{Event, Subscriber};
use tracing_subscriber::layer::{Context, Layer, SubscriberExt};
use tracing_subscriber::registry::LookupSpan;

const ROTATE_BYTES: u64 = 20 * 1024 * 1024;

struct Sink {
    path: PathBuf,
    file: Mutex<Option<File>>,
    otlp: Option<tokio::sync::mpsc::UnboundedSender<Value>>,
}

static SINK: OnceLock<Sink> = OnceLock::new();

pub fn file_path(dir: &Path) -> PathBuf {
    dir.join("traces.jsonl")
}

/// Installs the span layer. Call once, inside the tokio runtime when OTLP export may be on.
pub fn init(dir: &Path) {
    let otlp = std::env::var("OTEL_EXPORTER_OTLP_ENDPOINT")
        .ok()
        .filter(|s| !s.is_empty())
        .map(|ep| {
            let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
            tokio::spawn(export_otlp(ep, rx));
            tx
        });
    let _ = SINK.set(Sink {
        path: file_path(dir),
        file: Mutex::new(None),
        otlp,
    });
    let _ = tracing::subscriber::set_global_default(tracing_subscriber::registry().with(SpanLayer));
}

/// Appends one finished span record. Tablet spans arrive here too.
pub fn write(rec: Value) {
    let Some(sink) = SINK.get() else { return };
    if let Some(tx) = &sink.otlp {
        let _ = tx.send(rec.clone());
    }
    let mut guard = sink.file.lock().unwrap();
    if guard
        .as_ref()
        .and_then(|f| f.metadata().ok())
        .is_some_and(|m| m.len() > ROTATE_BYTES)
    {
        *guard = None;
        let _ = std::fs::rename(&sink.path, sink.path.with_extension("1.jsonl"));
    }
    if guard.is_none() {
        *guard = OpenOptions::new().create(true).append(true).open(&sink.path).ok();
    }
    if let Some(f) = guard.as_mut() {
        let _ = writeln!(f, "{rec}");
    }
}

/// W3C traceparent of `span`, so detached work can join the same trace.
pub fn traceparent_of(span: &tracing::Span) -> String {
    let Some(id) = span.id() else { return String::new() };
    tracing::dispatcher::get_default(|d| {
        d.downcast_ref::<tracing_subscriber::Registry>()
            .and_then(|r| r.span(&id))
            .and_then(|s| {
                s.extensions()
                    .get::<SpanData>()
                    .map(|sd| format!("00-{}-{}-01", sd.trace_id, sd.span_id))
            })
            .unwrap_or_default()
    })
}

pub fn rand_hex(bytes: usize) -> String {
    let mut b = vec![0u8; bytes];
    if let Ok(mut f) = File::open("/dev/urandom") {
        use std::io::Read;
        let _ = f.read_exact(&mut b);
    }
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn unix_ms() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64() * 1000.0)
        .unwrap_or(0.0)
}

/// `00-<trace>-<span>-<flags>` -> (trace_id, span_id)
pub fn parse_traceparent(tp: &str) -> Option<(String, String)> {
    let p: Vec<&str> = tp.trim().split('-').collect();
    (p.len() == 4 && p[1].len() == 32 && p[2].len() == 16).then(|| (p[1].to_string(), p[2].to_string()))
}

struct SpanData {
    trace_id: String,
    span_id: String,
    parent_id: Option<String>,
    start_ms: f64,
    start: Instant,
    attrs: Map<String, Value>,
    error: Option<String>,
}

#[derive(Default)]
struct Fields {
    attrs: Map<String, Value>,
    traceparent: Option<String>,
    error: Option<String>,
    message: Option<String>,
}

impl Visit for Fields {
    fn record_str(&mut self, f: &Field, v: &str) {
        match f.name() {
            "traceparent" => self.traceparent = Some(v.to_string()).filter(|s| !s.is_empty()),
            "error" => self.error = Some(v.to_string()),
            "message" => self.message = Some(v.to_string()),
            n => {
                self.attrs.insert(n.to_string(), json!(v));
            }
        }
    }
    fn record_u64(&mut self, f: &Field, v: u64) {
        self.attrs.insert(f.name().to_string(), json!(v));
    }
    fn record_i64(&mut self, f: &Field, v: i64) {
        self.attrs.insert(f.name().to_string(), json!(v));
    }
    fn record_bool(&mut self, f: &Field, v: bool) {
        self.attrs.insert(f.name().to_string(), json!(v));
    }
    fn record_f64(&mut self, f: &Field, v: f64) {
        self.attrs.insert(f.name().to_string(), json!(v));
    }
    fn record_debug(&mut self, f: &Field, v: &dyn std::fmt::Debug) {
        self.record_str(f, &format!("{v:?}"));
    }
}

struct SpanLayer;

impl<S: Subscriber + for<'a> LookupSpan<'a>> Layer<S> for SpanLayer {
    // iroh and quinn emit thousands of internal spans per request; only the hub's own are worth keeping
    fn enabled(&self, meta: &tracing::Metadata<'_>, _ctx: Context<'_, S>) -> bool {
        if meta.is_span() {
            meta.name().starts_with("hub.")
        } else {
            meta.target().starts_with("reader")
        }
    }

    fn on_new_span(&self, attrs: &Attributes<'_>, id: &Id, ctx: Context<'_, S>) {
        let Some(span) = ctx.span(id) else { return };
        let mut f = Fields::default();
        attrs.record(&mut f);
        let (trace_id, parent_id) = if let Some((t, p)) = f.traceparent.as_deref().and_then(parse_traceparent) {
            (t, Some(p))
        } else if let Some(parent) = span.parent() {
            let ext = parent.extensions();
            match ext.get::<SpanData>() {
                Some(d) => (d.trace_id.clone(), Some(d.span_id.clone())),
                None => (rand_hex(16), None),
            }
        } else {
            (rand_hex(16), None)
        };
        span.extensions_mut().insert(SpanData {
            trace_id,
            span_id: rand_hex(8),
            parent_id,
            start_ms: unix_ms(),
            start: Instant::now(),
            attrs: f.attrs,
            error: f.error,
        });
    }

    fn on_record(&self, id: &Id, values: &Record<'_>, ctx: Context<'_, S>) {
        let Some(span) = ctx.span(id) else { return };
        let mut f = Fields::default();
        values.record(&mut f);
        if let Some(d) = span.extensions_mut().get_mut::<SpanData>() {
            d.attrs.extend(f.attrs);
            if f.error.is_some() {
                d.error = f.error;
            }
        }
    }

    fn on_event(&self, event: &Event<'_>, ctx: Context<'_, S>) {
        let Some(span) = ctx.event_span(event) else { return };
        let mut f = Fields::default();
        event.record(&mut f);
        let is_err = *event.metadata().level() <= tracing::Level::WARN;
        if let Some(d) = span.extensions_mut().get_mut::<SpanData>()
            && let Some(msg) = f.message.or(f.error.clone())
        {
            let notes = d.attrs.entry("notes").or_insert_with(|| json!([]));
            if let Some(a) = notes.as_array_mut() {
                a.push(json!(msg));
            }
            if is_err && d.error.is_none() {
                d.error = Some(f.error.unwrap_or(msg));
            }
        }
    }

    fn on_close(&self, id: Id, ctx: Context<'_, S>) {
        let Some(span) = ctx.span(&id) else { return };
        let Some(d) = span.extensions_mut().remove::<SpanData>() else {
            return;
        };
        write(json!({
            "source": "hub",
            "trace_id": d.trace_id,
            "span_id": d.span_id,
            "parent_id": d.parent_id,
            "name": span.name(),
            "start": d.start_ms as i64,
            "duration_ms": (d.start.elapsed().as_secs_f64() * 1000.0 * 10.0).round() / 10.0,
            "status": if d.error.is_some() { "error" } else { "ok" },
            "error": d.error,
            "attrs": d.attrs,
        }));
    }
}

fn otlp_span(rec: &Value) -> Value {
    let attrs: Vec<Value> = rec["attrs"]
        .as_object()
        .map(|m| {
            m.iter()
                .map(|(k, v)| json!({"key": k, "value": {"stringValue": v.as_str().map(String::from).unwrap_or_else(|| v.to_string())}}))
                .collect()
        })
        .unwrap_or_default();
    let start = rec["start"].as_f64().unwrap_or(0.0);
    let end = start + rec["duration_ms"].as_f64().unwrap_or(0.0);
    let mut s = json!({
        "traceId": rec["trace_id"],
        "spanId": rec["span_id"],
        "name": rec["name"],
        "kind": 1,
        "startTimeUnixNano": format!("{}", (start * 1e6) as u128),
        "endTimeUnixNano": format!("{}", (end * 1e6) as u128),
        "attributes": attrs,
        "status": if rec["status"] == "error" { json!({"code": 2, "message": rec["error"]}) } else { json!({"code": 1}) },
    });
    if let Some(p) = rec["parent_id"].as_str() {
        s["parentSpanId"] = json!(p);
    }
    s
}

async fn export_otlp(endpoint: String, mut rx: tokio::sync::mpsc::UnboundedReceiver<Value>) {
    let url = format!("{}/v1/traces", endpoint.trim_end_matches('/'));
    let client = reqwest::Client::new();
    loop {
        let Some(first) = rx.recv().await else { return };
        let mut batch = vec![first];
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(5);
        while batch.len() < 512 {
            match tokio::time::timeout_at(deadline, rx.recv()).await {
                Ok(Some(r)) => batch.push(r),
                _ => break,
            }
        }
        let mut by_source: std::collections::BTreeMap<String, Vec<Value>> = Default::default();
        for r in &batch {
            by_source
                .entry(r["source"].as_str().unwrap_or("hub").to_string())
                .or_default()
                .push(otlp_span(r));
        }
        let resource_spans: Vec<Value> = by_source
            .into_iter()
            .map(|(src, spans)| {
                json!({
                    "resource": {"attributes": [{"key": "service.name", "value": {"stringValue": format!("reader-{src}")}}]},
                    "scopeSpans": [{"scope": {"name": "reader"}, "spans": spans}],
                })
            })
            .collect();
        let _ = client.post(&url).json(&json!({"resourceSpans": resource_spans})).send().await;
    }
}
