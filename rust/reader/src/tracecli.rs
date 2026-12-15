//! `reader trace` and `reader logs`: read traces.jsonl from both the hub and the tablet.
use anyhow::Result;
use serde_json::Value;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::{BufRead, BufReader, IsTerminal, Read, Seek, SeekFrom};
use std::path::Path;
use std::time::Duration;

const SUMMARY_KEYS: &[&str] = &[
    "method",
    "path",
    "transport",
    "peer",
    "status",
    "doc",
    "thread",
    "label",
    "kind",
    "reason",
    "decision",
    "events",
    "seq",
    "since",
    "pane",
    "delivered",
    "device",
    "chars",
    "spans",
    "from",
    "to",
];

struct Paint(bool);

impl Paint {
    fn wrap(&self, code: &str, s: &str) -> String {
        if self.0 { format!("\x1b[{code}m{s}\x1b[0m") } else { s.to_string() }
    }
    fn red(&self, s: &str) -> String {
        self.wrap("31", s)
    }
    fn dim(&self, s: &str) -> String {
        self.wrap("2", s)
    }
    fn bold(&self, s: &str) -> String {
        self.wrap("1", s)
    }
    fn cyan(&self, s: &str) -> String {
        self.wrap("36", s)
    }
}

fn load(path: &Path) -> Vec<Value> {
    let mut out = vec![];
    for p in [path.with_extension("1.jsonl"), path.to_path_buf()] {
        if let Ok(f) = std::fs::File::open(&p) {
            out.extend(
                BufReader::new(f)
                    .lines()
                    .map_while(|l| l.ok())
                    .filter_map(|l| serde_json::from_str::<Value>(&l).ok()),
            );
        }
    }
    out.sort_by_key(start);
    out
}

fn start(s: &Value) -> i64 {
    s["start"].as_i64().unwrap_or(0)
}

fn attr(s: &Value, k: &str) -> String {
    match &s["attrs"][k] {
        Value::Null => String::new(),
        Value::String(v) => v.clone(),
        v => v.to_string(),
    }
}

fn line(s: &Value, depth: usize, p: &Paint) -> String {
    let t = chrono::DateTime::from_timestamp_millis(start(s))
        .map(|d| d.with_timezone(&chrono::Local).format("%H:%M:%S%.3f").to_string())
        .unwrap_or_default();
    let dur = s["duration_ms"].as_f64().unwrap_or(0.0);
    let dur = if dur >= 1000.0 {
        format!("{:.1}s", dur / 1000.0)
    } else if dur >= 10.0 {
        format!("{dur:.0}ms")
    } else {
        format!("{dur:.1}ms")
    };
    let src = if s["source"] == "tablet" {
        p.cyan("tablet")
    } else {
        p.dim("hub   ")
    };
    let mut parts: Vec<String> = SUMMARY_KEYS
        .iter()
        .filter_map(|k| {
            let v = attr(s, k);
            (!v.is_empty() && v != "\"\"").then(|| format!("{k}={v}"))
        })
        .collect();
    if let Some(n) = s["attrs"]["notes"].as_array().filter(|a| !a.is_empty()) {
        parts.push(format!(
            "notes={}",
            n.iter().filter_map(|v| v.as_str()).collect::<Vec<_>>().join("; ")
        ));
    }
    let mut out = format!(
        "{} {} {}{} {} {}",
        p.dim(&t),
        src,
        "  ".repeat(depth),
        p.bold(s["name"].as_str().unwrap_or("?")),
        p.dim(&dur),
        parts.join(" ")
    );
    if s["status"] == "error" {
        out += &p.red(&format!(" ERROR {}", s["error"].as_str().unwrap_or("")));
    }
    out
}

fn print_tree(spans: &[&Value], p: &Paint) {
    let ids: HashSet<&str> = spans.iter().filter_map(|s| s["span_id"].as_str()).collect();
    let mut kids: HashMap<&str, Vec<&Value>> = HashMap::new();
    let mut roots = vec![];
    for s in spans {
        match s["parent_id"].as_str().filter(|p| ids.contains(p)) {
            Some(parent) => kids.entry(parent).or_default().push(s),
            None => roots.push(*s),
        }
    }
    fn walk(s: &Value, depth: usize, kids: &HashMap<&str, Vec<&Value>>, p: &Paint) {
        println!("{}", line(s, depth, p));
        if let Some(ch) = s["span_id"].as_str().and_then(|id| kids.get(id)) {
            for c in ch {
                walk(c, depth + 1, kids, p);
            }
        }
    }
    for r in roots {
        walk(r, 0, &kids, p);
    }
}

/// Polls with no events and nothing else in the trace drown out everything useful.
fn idle_poll(trace: &[&Value]) -> bool {
    trace.iter().all(|s| {
        let n = s["name"].as_str().unwrap_or("");
        let path = attr(s, "path");
        let ev = attr(s, "events");
        let poll_span = n == "poll" || path.starts_with("/events");
        poll_span && s["status"] != "error" && (ev.is_empty() || ev == "0")
    })
}

fn group(spans: &[Value]) -> BTreeMap<i64, Vec<&Value>> {
    let mut by_trace: HashMap<&str, Vec<&Value>> = HashMap::new();
    for s in spans {
        by_trace.entry(s["trace_id"].as_str().unwrap_or("")).or_default().push(s);
    }
    let mut ordered = BTreeMap::new();
    for (i, (_, mut v)) in by_trace.into_iter().enumerate() {
        v.sort_by_key(|s| start(s));
        // index keeps traces that start in the same millisecond apart
        ordered.insert(start(v[0]) * 1000 + i as i64 % 1000, v);
    }
    ordered
}

pub fn trace(path: &Path, args: &[String]) -> Result<()> {
    let p = Paint(std::io::stdout().is_terminal());
    let spans = load(path);
    if spans.is_empty() {
        println!("no spans yet in {}", path.display());
        return Ok(());
    }
    let all = args.iter().any(|a| a == "--all");
    let filter = args.iter().find(|a| !a.starts_with("--"));
    let traces = group(&spans);
    let picked: Vec<&Vec<&Value>> = match filter {
        None => {
            let busy: Vec<&Vec<&Value>> = traces.values().filter(|t| all || !idle_poll(t)).collect();
            let hidden = traces.len() - busy.len();
            if hidden > 0 {
                println!("{}", p.dim(&format!("({hidden} idle polls hidden, --all to show)")));
            }
            busy.into_iter().rev().take(20).collect::<Vec<_>>().into_iter().rev().collect()
        }
        Some(f) => {
            let f = f.trim_start_matches('#');
            let is_trace_id = f.len() == 32 && f.chars().all(|c| c.is_ascii_hexdigit());
            traces
                .values()
                .filter(|t| {
                    t.iter().any(|s| {
                        if is_trace_id {
                            s["trace_id"] == *f
                        } else {
                            attr(s, "label") == f || attr(s, "thread") == f || attr(s, "doc") == f
                        }
                    })
                })
                .collect()
        }
    };
    if picked.is_empty() {
        println!("no traces match");
    }
    for t in picked {
        println!("{}", p.dim(&format!("trace {}", t[0]["trace_id"].as_str().unwrap_or(""))));
        print_tree(t, &p);
    }
    Ok(())
}

fn parse_since(s: &str) -> Option<i64> {
    let (n, unit) = s.split_at(s.find(|c: char| !c.is_ascii_digit())?);
    let n: i64 = n.parse().ok()?;
    let secs = match unit {
        "s" => n,
        "m" => n * 60,
        "h" => n * 3600,
        "d" => n * 86400,
        _ => return None,
    };
    Some(chrono::Utc::now().timestamp_millis() - secs * 1000)
}

pub fn logs(path: &Path, args: &[String]) -> Result<()> {
    let p = Paint(std::io::stdout().is_terminal());
    let follow = args.iter().any(|a| a == "-f" || a == "--follow");
    let opt = |name: &str| args.iter().position(|a| a == name).and_then(|i| args.get(i + 1)).cloned();
    let since = opt("--since").and_then(|s| parse_since(&s)).unwrap_or(0);
    let grep = opt("--grep").map(|g| g.to_lowercase());
    let show = |s: &Value| start(s) >= since && grep.as_ref().is_none_or(|g| s.to_string().to_lowercase().contains(g.as_str()));
    let spans = load(path);
    let skip = if follow && since == 0 { spans.len().saturating_sub(20) } else { 0 };
    for s in spans.iter().skip(skip).filter(|s| show(s)) {
        println!("{}", line(s, 0, &p));
    }
    if !follow {
        return Ok(());
    }
    let mut pos = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let mut buf = String::new();
    loop {
        std::thread::sleep(Duration::from_millis(500));
        let len = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
        if len < pos {
            pos = 0;
        }
        if len == pos {
            continue;
        }
        let mut f = std::fs::File::open(path)?;
        f.seek(SeekFrom::Start(pos))?;
        let mut chunk = String::new();
        f.read_to_string(&mut chunk)?;
        pos += chunk.len() as u64;
        buf += &chunk;
        while let Some(i) = buf.find('\n') {
            let l: String = buf.drain(..=i).collect();
            if let Ok(s) = serde_json::from_str::<Value>(l.trim())
                && show(&s)
            {
                println!("{}", line(&s, 0, &p));
            }
        }
    }
}
