use super::*;
use tokio::sync::Semaphore;

pub const FIXED_PAGES: [&str; 3] = ["today", "later", "someday"];

#[derive(Serialize, Deserialize, Default)]
pub struct Todos {
    #[serde(default)]
    next: u64,
    #[serde(default)]
    items: BTreeMap<String, Todo>,
    #[serde(default)]
    pages: BTreeMap<String, String>,
}

#[derive(Serialize, Deserialize, Clone, Default)]
pub struct Note {
    author: String,
    text: String,
    at: i64,
}

#[derive(Serialize, Deserialize, Clone, Default)]
pub struct Todo {
    id: String,
    n: u64,
    page: String,
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    ink: Option<String>,
    #[serde(default)]
    ink_rev: u64,
    #[serde(default)]
    read_rev: u64,
    author: String,
    created: i64,
    updated: i64,
    #[serde(default)]
    done: bool,
    #[serde(default)]
    done_at: Option<i64>,
    #[serde(default)]
    done_by: Option<String>,
    #[serde(default)]
    due: Option<String>,
    #[serde(default)]
    pane: Option<String>,
    #[serde(default)]
    status: String,
    #[serde(default)]
    deleted: bool,
    #[serde(default)]
    notes_ink: Option<String>,
    #[serde(default)]
    notes_rev: u64,
    #[serde(default)]
    notes: Vec<Note>,
    #[serde(default)]
    color: Option<String>,
    #[serde(default)]
    detail: Option<String>,
    #[serde(default)]
    detail_at: i64,
    #[serde(default)]
    parent: Option<String>,
}

impl Todo {
    fn public(&self, pages: &BTreeMap<String, String>) -> Value {
        json!({
            "id": self.id, "n": self.n, "page": self.page, "page_title": pages.get(&self.page), "text": self.text,
            "has_ink": self.ink.is_some(), "ink_rev": self.ink_rev, "read_rev": self.read_rev, "author": self.author,
            "created": self.created, "updated": self.updated, "done": self.done, "done_at": self.done_at, "done_by": self.done_by,
            "due": self.due, "status": self.status, "deleted": self.deleted,
            "notes_rev": self.notes_rev, "has_notes_ink": self.notes_ink.is_some(), "notes": self.notes, "color": self.color, "detail": self.detail, "detail_at": self.detail_at, "parent": self.parent,
        })
    }

    fn local(&self, pages: &BTreeMap<String, String>) -> Value {
        let mut v = self.public(pages);
        v["ink"] = json!(self.ink);
        v["pane"] = json!(self.pane);
        v["notes_ink"] = json!(self.notes_ink);
        v
    }
}

pub struct TodoHub {
    list: Mutex<Todos>,
    reads: Semaphore,
    read_cmd: Option<Vec<String>>,
    default_pane: Option<String>,
}

impl TodoHub {
    pub fn load(dir: &Path) -> TodoHub {
        let list = std::fs::read_to_string(dir.join("todos.json"))
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        TodoHub {
            list: Mutex::new(list),
            reads: Semaphore::new(2),
            read_cmd: cmd_setting("READER_TODO_READ", "todo_read"),
            default_pane: std::env::var("READER_TODO_PANE")
                .ok()
                .or_else(|| config_value("todo_pane"))
                .filter(|s| !s.trim().is_empty()),
        }
    }
}

const DETAIL_MAX: usize = 20_000;

fn detail_of(b: &Value) -> Option<String> {
    let d: String = b.get("detail")?.as_str()?.chars().take(DETAIL_MAX).collect();
    Some(d.trim().to_string())
}

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

fn valid_id(s: &str) -> bool {
    (1..=64).contains(&s.len()) && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
}

fn valid_page(s: &str) -> bool {
    FIXED_PAGES.contains(&s) || (s.starts_with('p') && valid_id(s))
}

pub const COLORS: [&str; 4] = ["blue", "green", "teal", "grey"];

/// "" clears the category.
fn valid_color(s: &str) -> bool {
    s.is_empty() || COLORS.contains(&s)
}

fn valid_due(s: &str) -> bool {
    chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").is_ok()
}

const READ_PROMPT: &str = "The image at the path below is one handwritten line from a to-do list. Read it with the Read tool and reply with only the words written, on one line, without quotes or commentary. Expand obvious abbreviations only if certain. If nothing is legible reply with a single ?";

impl Hub {
    fn save_todos(&self, t: &Todos) {
        if let Ok(s) = serde_json::to_string(t)
            && let Err(e) = write_private(&self.dir.join("todos.json"), &s)
        {
            log(&format!("todos.json write failed: {e}"));
        }
    }

    fn todo_ref(t: &Todos, r: &str) -> Option<String> {
        let num = r.trim_start_matches(['T', 't', '#']);
        t.items
            .iter()
            .find(|(id, it)| id.as_str() == r || num.parse::<u64>().is_ok_and(|n| n == it.n))
            .map(|(id, _)| id.clone())
    }

    fn emit_todo(&self, id: &str) {
        let v = {
            let t = self.todo.list.lock().unwrap();
            let Some(it) = t.items.get(id) else { return };
            it.public(&t.pages)
        };
        self.emit(json!({"type": "todo", "todo": v}));
    }

    pub fn resume_todo_reads(self: &Arc<Self>) {
        let pending: Vec<(String, u64, String)> = {
            let t = self.todo.list.lock().unwrap();
            t.items
                .values()
                .filter(|i| !i.deleted && i.read_rev < i.ink_rev)
                .filter_map(|i| Some((i.id.clone(), i.ink_rev, i.ink.clone()?)))
                .collect()
        };
        for (id, rev, f) in pending {
            let span = info_span!(parent: None, "hub.todo.read", todo = id.as_str(), rev, resumed = true, chars = Empty, error = Empty);
            tokio::spawn(self.clone().read_ink(id, rev, f).instrument(span));
        }
    }

    fn read_argv(&self, png: &str) -> Option<Vec<String>> {
        if let Some(c) = &self.todo.read_cmd {
            let mut v = c.clone();
            v.push(png.to_string());
            return Some(v);
        }
        let on_path = std::env::var("PATH")
            .unwrap_or_default()
            .split(':')
            .any(|d| Path::new(d).join("claude").is_file());
        on_path.then(|| {
            vec![
                "claude".into(),
                "-p".into(),
                format!("{READ_PROMPT}\n\n{png}"),
                "--model".into(),
                "haiku".into(),
                "--allowedTools".into(),
                "Read".into(),
            ]
        })
    }

    async fn read_ink(self: Arc<Self>, id: String, rev: u64, png: String) {
        let _permit = self.todo.reads.acquire().await;
        let still_wanted = self
            .todo
            .list
            .lock()
            .unwrap()
            .items
            .get(&id)
            .is_some_and(|i| i.ink_rev == rev && !i.deleted);
        if !still_wanted {
            return;
        }
        let span = Span::current();
        let (text, status) = match self.read_argv(&png) {
            None => {
                span.record("error", "no reader command: set READER_TODO_READ or install the claude CLI");
                (None, "unread")
            }
            Some(argv) => {
                let mut cmd = command(&argv);
                if self.todo.read_cmd.is_none() {
                    // a hub started from a Claude Code session must not hand that session's identity to the reader it spawns
                    for (k, _) in std::env::vars().filter(|(k, _)| k.starts_with("CLAUDE")) {
                        cmd.env_remove(k);
                    }
                }
                if let Some(d) = Path::new(&png).parent() {
                    cmd.current_dir(d);
                }
                cmd.stdin(std::process::Stdio::null());
                match tokio::time::timeout(Duration::from_secs(180), cmd.output()).await {
                    Ok(Ok(out)) if out.status.success() => {
                        let raw = String::from_utf8_lossy(&out.stdout);
                        let line = raw
                            .lines()
                            .rev()
                            .map(|l| one_line(l, 300))
                            .find(|l| !l.is_empty())
                            .unwrap_or_default();
                        let line = line.trim_matches(['"', '\'']).to_string();
                        span.record("chars", line.len());
                        if line.is_empty() || line == "?" {
                            (None, "unreadable")
                        } else {
                            (Some(line), "")
                        }
                    }
                    Ok(Ok(out)) => {
                        span.record(
                            "error",
                            format!(
                                "reader exited {}: {}",
                                out.status,
                                String::from_utf8_lossy(&out.stderr).chars().take(200).collect::<String>()
                            )
                            .as_str(),
                        );
                        (None, "unread")
                    }
                    Ok(Err(e)) => {
                        span.record("error", e.to_string().as_str());
                        (None, "unread")
                    }
                    Err(_) => {
                        span.record("error", "reader timed out");
                        (None, "unread")
                    }
                }
            }
        };
        {
            let mut t = self.todo.list.lock().unwrap();
            let Some(it) = t.items.get_mut(&id).filter(|i| i.ink_rev == rev) else {
                return;
            };
            if text.is_some() || it.text.is_none() {
                it.text = text.or(it.text.take());
            }
            it.read_rev = rev;
            it.status = status.into();
            self.save_todos(&t);
        }
        log(&format!("todo {id} read: {status}"));
        self.emit_todo(&id);
    }

    pub(super) async fn todo_get(self: &Arc<Self>, path: &str) -> (u16, Value) {
        let t = self.todo.list.lock().unwrap();
        let full = path == "/todos/local";
        if path != "/todos" && !full {
            return (404, json!({}));
        }
        let items: Vec<Value> = t
            .items
            .values()
            .filter(|i| !i.deleted)
            .map(|i| if full { i.local(&t.pages) } else { i.public(&t.pages) })
            .collect();
        let pages: Vec<Value> = t.pages.iter().map(|(id, title)| json!({"id": id, "title": title})).collect();
        Span::current().record("events", items.len());
        (200, json!({"todos": items, "pages": pages}))
    }

    pub(super) async fn todo_post(self: &Arc<Self>, path: &str, b: Value) -> (u16, Value) {
        let s = |k: &str| b.get(k).and_then(|v| v.as_str()).map(String::from);
        let op = s("op");
        match path {
            "/todos/upsert" => self.todo_upsert(&b).await,
            "/todos/add" => {
                let text = one_line(&s("text").unwrap_or_default(), 300);
                if text.is_empty() {
                    return (400, json!({"error": "text required"}));
                }
                let mut page = s("page").unwrap_or_else(|| "today".into());
                if !valid_page(&page) {
                    return (400, json!({"error": "page must be today, later or someday"}));
                }
                let parent = match s("parent") {
                    None => None,
                    Some(r) => {
                        let t = self.todo.list.lock().unwrap();
                        let Some(pid) = Self::todo_ref(&t, &r) else {
                            return (404, json!({"error": format!("no todo {r}")}));
                        };
                        page = t.items[&pid].page.clone();
                        Some(pid)
                    }
                };
                if let Some(d) = s("due").filter(|d| !valid_due(d)) {
                    return (400, json!({"error": format!("due must be YYYY-MM-DD, got {d}")}));
                }
                let id = format!("c{}", chrono::Utc::now().timestamp_nanos_opt().unwrap_or_default());
                let detail = detail_of(&b).filter(|d| !d.is_empty());
                let n = {
                    let mut t = self.todo.list.lock().unwrap();
                    t.next += 1;
                    let n = t.next;
                    let ts = now_ms();
                    t.items.insert(
                        id.clone(),
                        Todo {
                            id: id.clone(),
                            n,
                            page,
                            text: Some(text),
                            ink: None,
                            ink_rev: 0,
                            read_rev: 0,
                            author: "claude".into(),
                            created: ts,
                            updated: ts,
                            done: false,
                            done_at: None,
                            done_by: None,
                            due: s("due"),
                            pane: s("pane").filter(|p| !p.is_empty()),
                            status: String::new(),
                            deleted: false,
                            detail_at: if detail.is_some() { ts } else { 0 },
                            detail,
                            parent,
                            ..Default::default()
                        },
                    );
                    self.save_todos(&t);
                    n
                };
                Span::current().record("label", n);
                self.emit_todo(&id);
                (200, json!({"id": id, "n": n}))
            }
            "/todos/set" => {
                let r = b
                    .get("ref")
                    .map(|v| v.as_str().map(String::from).unwrap_or_else(|| v.to_string()))
                    .unwrap_or_default();
                let by = s("author").unwrap_or_else(|| "claude".into());
                if let Some(p) = s("page").filter(|p| !valid_page(p)) {
                    return (400, json!({"error": format!("unknown page {p}")}));
                }
                if let Some(d) = s("due").filter(|d| !d.is_empty() && !valid_due(d)) {
                    return (400, json!({"error": format!("due must be YYYY-MM-DD, got {d}")}));
                }
                if let Some(c) = s("color").filter(|c| !valid_color(c)) {
                    return (
                        400,
                        json!({"error": format!("color must be one of {} or none, got {c}", COLORS.join(", "))}),
                    );
                }
                let id = {
                    let mut t = self.todo.list.lock().unwrap();
                    let Some(id) = Self::todo_ref(&t, &r) else {
                        return (404, json!({"error": format!("no todo {r}")}));
                    };
                    let it = t.items.get_mut(&id).unwrap();
                    if let Some(done) = b.get("done").and_then(|v| v.as_bool()) {
                        it.done = done;
                        it.done_at = done.then(now_ms);
                        it.done_by = done.then(|| by.clone());
                    }
                    if let Some(p) = s("page") {
                        it.page = p;
                    }
                    if let Some(d) = s("due") {
                        it.due = Some(d).filter(|d| !d.is_empty());
                    }
                    if let Some(x) = s("text") {
                        it.text = Some(one_line(&x, 300));
                    }
                    if let Some(c) = s("color") {
                        it.color = Some(c).filter(|c| !c.is_empty());
                    }
                    // the detail is Claude's write-up; the tablet only reads it
                    if let Some(dt) = detail_of(&b).filter(|_| by == "claude") {
                        it.detail = Some(dt).filter(|x| !x.is_empty());
                        it.detail_at = now_ms();
                    }
                    if let Some(del) = b.get("deleted").and_then(|v| v.as_bool()) {
                        it.deleted = del;
                    }
                    it.updated = now_ms();
                    self.save_todos(&t);
                    id
                };
                self.emit_todo(&id);
                (200, json!({"ok": true, "id": id}))
            }
            "/todos/note" => {
                let r = b
                    .get("ref")
                    .map(|v| v.as_str().map(String::from).unwrap_or_else(|| v.to_string()))
                    .unwrap_or_default();
                let text: String = s("text")
                    .unwrap_or_default()
                    .chars()
                    .take(4000)
                    .collect::<String>()
                    .trim()
                    .to_string();
                if text.is_empty() {
                    return (400, json!({"error": "text required"}));
                }
                let id = {
                    let mut t = self.todo.list.lock().unwrap();
                    let Some(id) = Self::todo_ref(&t, &r) else {
                        return (404, json!({"error": format!("no todo {r}")}));
                    };
                    let it = t.items.get_mut(&id).unwrap();
                    it.notes.push(Note {
                        author: "claude".into(),
                        text,
                        at: now_ms(),
                    });
                    self.save_todos(&t);
                    id
                };
                self.emit_todo(&id);
                (200, json!({"ok": true}))
            }
            "/todos/notes" => {
                let id = s("id").unwrap_or_default();
                let rev = b.get("notes_rev").and_then(|v| v.as_u64()).unwrap_or(0);
                let Some(png) = b
                    .get("png_b64")
                    .and_then(|v| v.as_str())
                    .and_then(|x| base64::engine::general_purpose::STANDARD.decode(x).ok())
                else {
                    return (400, json!({"error": "png required"}));
                };
                Span::current().record("thread", id.as_str());
                let dir = self.files.join("todo");
                let changed = {
                    let mut t = self.todo.list.lock().unwrap();
                    let Some(it) = t.items.get_mut(&id) else {
                        return (404, json!({"error": "unknown todo"}));
                    };
                    if rev <= it.notes_rev {
                        false
                    } else {
                        let _ = std::fs::create_dir_all(&dir);
                        let f = dir.join(format!("{}-notes-{rev}.png", slug(&id)));
                        if std::fs::write(&f, png).is_err() {
                            return (500, json!({"error": "could not store notes"}));
                        }
                        if let Some(old) = it.notes_ink.replace(f.to_string_lossy().to_string()) {
                            let _ = std::fs::remove_file(old);
                        }
                        it.notes_rev = rev;
                        self.save_todos(&t);
                        true
                    }
                };
                if changed {
                    self.emit_todo(&id);
                }
                (200, json!({"ok": true}))
            }
            "/todos/handoff" => {
                let id = s("id").unwrap_or_default();
                let found = {
                    let mut st = self.st.lock().unwrap();
                    if Self::seen_op(&mut st, op.as_deref()) {
                        return (200, json!({"ok": true, "duplicate": true}));
                    }
                    self.todo.list.lock().unwrap().items.get(&id).cloned()
                };
                let Some(it) = found else {
                    return (404, json!({"error": "unknown todo"}));
                };
                let Some(pane) = it.pane.clone().or(self.todo.default_pane.clone()) else {
                    return (409, json!({"error": "no session to hand to: set todo_pane"}));
                };
                let page = self
                    .todo
                    .list
                    .lock()
                    .unwrap()
                    .pages
                    .get(&it.page)
                    .cloned()
                    .unwrap_or_else(|| it.page.clone());
                let days = (now_ms() - it.created) / 86_400_000;
                let mut lines = vec![
                    format!(
                        "[Reader] todo T{}: handed to you from the tablet ({} page, {})",
                        it.n,
                        one_line(&page, 60),
                        if days == 0 { "added today".into() } else { format!("{days}d old") }
                    ),
                    String::new(),
                    "My to-do:".into(),
                ];
                lines.extend(quoted(it.text.as_deref().unwrap_or("(handwritten, not read yet)"), 600));
                if let Some(f) = &it.ink {
                    lines.push(format!("Handwriting: {f}"));
                }
                if let Some(d) = &it.due {
                    lines.push(format!("Due {d}"));
                }
                if let Some(dt) = &it.detail {
                    lines.push("Detail you wrote when adding it:".into());
                    lines.extend(quoted(dt, 1500));
                }
                if let Some(f) = &it.notes_ink {
                    lines.push(format!("My notes page for it (handwriting and drawings, read the image): {f}"));
                }
                if !it.notes.is_empty() {
                    lines.push("Notes you added before:".into());
                    for n in it.notes.iter().filter(|n| n.author == "claude") {
                        lines.extend(quoted(&n.text, 600));
                    }
                }
                lines.push(String::new());
                lines.push(format!("Work on it with me. Notes for the tablet: reader todo note {} \"...\". When it is done: reader todo done {}. Follow-ups: reader todo add \"...\"", it.n, it.n));
                let text = lines.join("\n");
                self.set_todo_status(&id, "handing to claude");
                let hub = self.clone();
                let tp = crate::trace::traceparent_of(&Span::current());
                let span = info_span!(parent: None, "hub.todo.handoff", traceparent = tp.as_str(), todo = id.as_str(), pane = pane.as_str(), delivered = Empty, error = Empty);
                tokio::spawn(
                    async move {
                        let ok = hub.try_deliver(Some(pane), &text).await;
                        Span::current().record("delivered", ok);
                        hub.set_todo_status(&id, if ok { "with claude" } else { "not delivered" });
                    }
                    .instrument(span),
                );
                (200, json!({"ok": true}))
            }
            _ => (404, json!({})),
        }
    }

    fn set_todo_status(&self, id: &str, status: &str) {
        {
            let mut t = self.todo.list.lock().unwrap();
            let Some(it) = t.items.get_mut(id) else { return };
            it.status = status.into();
            self.save_todos(&t);
        }
        self.emit_todo(id);
    }

    async fn todo_upsert(self: &Arc<Self>, b: &Value) -> (u16, Value) {
        let s = |k: &str| b.get(k).and_then(|v| v.as_str()).map(String::from);
        let id = s("id").unwrap_or_default();
        if !valid_id(&id) {
            return (400, json!({"error": "bad todo id"}));
        }
        let page = s("page").unwrap_or_else(|| "today".into());
        if !valid_page(&page) {
            return (400, json!({"error": "bad page"}));
        }
        if let Some(d) = s("due").filter(|d| !d.is_empty() && !valid_due(d)) {
            return (400, json!({"error": format!("bad due date {d}")}));
        }
        if let Some(c) = s("color").filter(|c| !valid_color(c)) {
            return (400, json!({"error": format!("bad color {c}")}));
        }
        Span::current().record("thread", id.as_str());
        let png = b
            .get("png_b64")
            .and_then(|v| v.as_str())
            .and_then(|x| base64::engine::general_purpose::STANDARD.decode(x).ok());
        let ink_rev = b.get("ink_rev").and_then(|v| v.as_u64()).unwrap_or(0);
        let updated = b.get("updated").and_then(|v| v.as_i64()).unwrap_or_else(now_ms);
        let dir = self.files.join("todo");
        let mut read = None;
        let (n, changed) = {
            let mut t = self.todo.list.lock().unwrap();
            if let Some(title) = s("page_title").filter(|_| page.starts_with('p')) {
                t.pages.insert(page.clone(), one_line(&title, 60));
            }
            if !t.items.contains_key(&id) {
                t.next += 1;
                let n = t.next;
                t.items.insert(
                    id.clone(),
                    Todo {
                        id: id.clone(),
                        n,
                        page: page.clone(),
                        text: None,
                        ink: None,
                        ink_rev: 0,
                        read_rev: 0,
                        author: "me".into(),
                        created: b.get("created").and_then(|v| v.as_i64()).unwrap_or_else(now_ms),
                        updated: 0,
                        done: false,
                        done_at: None,
                        done_by: None,
                        due: None,
                        pane: None,
                        status: String::new(),
                        deleted: false,
                        ..Default::default()
                    },
                );
            }
            let it = t.items.get_mut(&id).unwrap();
            let mut changed = false;
            if let Some(bytes) = png.filter(|_| ink_rev > it.ink_rev) {
                let _ = std::fs::create_dir_all(&dir);
                let f = dir.join(format!("{}-{ink_rev}.png", slug(&id)));
                if std::fs::write(&f, bytes).is_ok() {
                    if let Some(old) = it.ink.replace(f.to_string_lossy().to_string()) {
                        let _ = std::fs::remove_file(old);
                    }
                    it.ink_rev = ink_rev;
                    it.status = "reading".into();
                    read = Some((ink_rev, f.to_string_lossy().to_string()));
                    changed = true;
                }
            }
            // last writer wins per item, so a change Claude made while the tablet was offline is not undone by an older edit
            if updated >= it.updated {
                if it.page != page {
                    it.page = page;
                    changed = true;
                }
                if let Some(done) = b.get("done").and_then(|v| v.as_bool()).filter(|d| *d != it.done) {
                    it.done = done;
                    it.done_at = done.then(now_ms);
                    it.done_by = done.then(|| "me".into());
                    changed = true;
                }
                if b.get("due").is_some() {
                    let due = s("due").filter(|d| !d.is_empty());
                    changed |= it.due != due;
                    it.due = due;
                }
                // false as well as true, so an undone delete comes back
                if let Some(del) = b.get("deleted").and_then(|v| v.as_bool()).filter(|d| *d != it.deleted) {
                    it.deleted = del;
                    changed = true;
                }
                if b.get("color").is_some() {
                    let c = s("color").filter(|c| !c.is_empty());
                    changed |= it.color != c;
                    it.color = c;
                }
                it.updated = updated;
            }
            if it.parent.is_none() {
                it.parent = s("parent").filter(|p| valid_id(p));
            }
            let n = it.n;
            self.save_todos(&t);
            (n, changed)
        };
        Span::current().record("label", n);
        if let Some((rev, f)) = read {
            let tp = crate::trace::traceparent_of(&Span::current());
            let span =
                info_span!(parent: None, "hub.todo.read", traceparent = tp.as_str(), todo = id.as_str(), rev, chars = Empty, error = Empty);
            tokio::spawn(self.clone().read_ink(id.clone(), rev, f).instrument(span));
        }
        if changed {
            self.emit_todo(&id);
        }
        (200, json!({"ok": true, "n": n}))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pages_and_ids() {
        assert!(valid_page("today") && valid_page("p1765800000000"));
        assert!(!valid_page("../x") && !valid_page("tomorrow") && !valid_page("p/x"));
        assert!(valid_id("i1765800000000-ab12") && !valid_id("") && !valid_id("a b"));
        assert!(valid_due("2026-12-31") && !valid_due("31/12/2026"));
    }

    #[test]
    fn refs_by_number_or_id() {
        let mut t = Todos::default();
        for (id, n) in [("ia", 1), ("ib", 12)] {
            t.items.insert(
                id.into(),
                Todo {
                    id: id.into(),
                    n,
                    page: "today".into(),
                    text: None,
                    ink: None,
                    ink_rev: 0,
                    read_rev: 0,
                    author: "me".into(),
                    created: 0,
                    updated: 0,
                    done: false,
                    done_at: None,
                    done_by: None,
                    due: None,
                    pane: None,
                    status: String::new(),
                    deleted: false,
                    ..Default::default()
                },
            );
        }
        assert_eq!(Hub::todo_ref(&t, "T12").as_deref(), Some("ib"));
        assert_eq!(Hub::todo_ref(&t, "1").as_deref(), Some("ia"));
        assert_eq!(Hub::todo_ref(&t, "ia").as_deref(), Some("ia"));
        assert_eq!(Hub::todo_ref(&t, "T3"), None);
    }
}
