use crate::{api_ok, ensure, pane};
use anyhow::{Context, Result, bail};
use serde_json::{Value, json};

const USAGE: &str = "reader todo ls [--all] | add \"title\" --detail - | --detail-file <md> [--page today|later|someday] [--due YYYY-MM-DD] [--cat must|nice|home|side] | detail <N> - | --file <md> | done <N> | undo <N> | move <N> <page> | due <N> <YYYY-MM-DD|none> | note <N> \"text\" | sub <N> \"text\" | cat <N> <must|nice|home|side|none> | show <N> | rm <N>";

/// Markdown from stdin (`-`) or a file.
fn read_detail(src: &str, file: bool) -> Result<String> {
    let text = if src == "-" && !file {
        let mut s = String::new();
        std::io::Read::read_to_string(&mut std::io::stdin(), &mut s)?;
        s
    } else {
        std::fs::read_to_string(src).with_context(|| format!("can't read {src}"))?
    };
    anyhow::ensure!(!text.trim().is_empty(), "the detail is empty");
    Ok(text)
}

const DETAIL_HINT: &str = "hint: give every todo a detail the owner can read on the tablet: what it is, why it matters or what it blocks, where (session, PR, branch, doc) and their next step. Add it with: reader todo detail N - <<'EOF' ... EOF";

fn flag<'a>(args: &'a [String], name: &str) -> Option<&'a str> {
    args.iter()
        .position(|a| a == name)
        .and_then(|i| args.get(i + 1))
        .map(String::as_str)
}

fn age(ms: i64) -> String {
    let d = (chrono::Utc::now().timestamp_millis() - ms) / 86_400_000;
    if d == 0 { "today".into() } else { format!("{d}d") }
}

fn line(t: &Value) -> String {
    let text = t["text"].as_str().map(String::from).unwrap_or_else(|| {
        if t["status"] == "unreadable" {
            "(handwriting, unreadable)".into()
        } else {
            "(handwriting, not read yet)".into()
        }
    });
    let mark = if t["done"].as_bool().unwrap_or(false) {
        "✓"
    } else if t["author"] == "claude" {
        "●"
    } else {
        "✎"
    };
    let mut s = format!(
        "  T{:<4} {mark} {text}  [{}]",
        t["n"].as_u64().unwrap_or(0),
        age(t["created"].as_i64().unwrap_or(0))
    );
    if let Some(c) = t["color"].as_str() {
        s += &format!(" ({})", category_name(c));
    }
    if let Some(d) = t["due"].as_str() {
        s += &format!(" due {d}");
    }
    if let Some(st) = t["status"].as_str().filter(|s| !s.is_empty() && *s != "unreadable") {
        s += &format!(" ({st})");
    }
    if t["has_notes_ink"].as_bool().unwrap_or(false) || t["notes"].as_array().is_some_and(|a| !a.is_empty()) || t["detail"].is_string() {
        s += " [notes]";
    }
    if t["done"].as_bool().unwrap_or(false) && t["done_by"] == "claude" {
        s += " by Claude";
    }
    s
}

const CATEGORIES: [(&str, &str); 4] = [("must", "blue"), ("nice", "teal"), ("home", "green"), ("side", "grey")];

/// Category name or its colour; "none" clears it.
fn category(c: &str) -> Result<&'static str> {
    let c = c.to_lowercase();
    if c == "none" {
        return Ok("");
    }
    CATEGORIES
        .iter()
        .find(|(name, col)| *name == c || *col == c)
        .map(|(_, col)| *col)
        .with_context(|| format!("category must be must, nice, home, side or none, got {c}"))
}

fn category_name(colour: &str) -> &str {
    CATEGORIES.iter().find(|(_, col)| *col == colour).map_or(colour, |(name, _)| name)
}

fn ls(args: &[String]) -> Result<()> {
    let v = api_ok("GET", "/todos/local", None)?;
    let all = args.iter().any(|a| a == "--all");
    let todos = v["todos"].as_array().cloned().unwrap_or_default();
    let mut pages: Vec<(String, String)> = ["today", "later", "someday"]
        .iter()
        .map(|p| (p.to_string(), p[..1].to_uppercase() + &p[1..]))
        .collect();
    for p in v["pages"].as_array().cloned().unwrap_or_default() {
        pages.push((p["id"].as_str().unwrap_or("").into(), p["title"].as_str().unwrap_or("Page").into()));
    }
    let week = chrono::Utc::now().timestamp_millis() - 7 * 86_400_000;
    for (id, title) in &pages {
        let mut open: Vec<&Value> = todos
            .iter()
            .filter(|t| t["page"] == id.as_str() && t["parent"].is_null() && !t["done"].as_bool().unwrap_or(false))
            .collect();
        open.sort_by_key(|t| t["created"].as_i64().unwrap_or(0));
        if open.is_empty() && id.starts_with('p') {
            continue;
        }
        println!("{title}");
        for t in open {
            let mut subs: Vec<&Value> = todos.iter().filter(|s| s["parent"] == t["id"]).collect();
            subs.sort_by_key(|s| s["created"].as_i64().unwrap_or(0));
            let done = subs.iter().filter(|s| s["done"].as_bool().unwrap_or(false)).count();
            match subs.len() {
                0 => println!("{}", line(t)),
                n => println!("{} {done}/{n} ({}%)", line(t), done * 100 / n),
            }
            subs.iter().for_each(|s| println!("    {}", line(s)));
        }
    }
    let mut done: Vec<&Value> = todos
        .iter()
        .filter(|t| t["parent"].is_null() && t["done"].as_bool().unwrap_or(false) && (all || t["done_at"].as_i64().unwrap_or(0) > week))
        .collect();
    done.sort_by_key(|t| -t["done_at"].as_i64().unwrap_or(0));
    if !done.is_empty() {
        println!("Done{}", if all { "" } else { " (last 7 days, --all for more)" });
        done.iter().for_each(|t| println!("{}", line(t)));
    }
    Ok(())
}

fn set(r: &str, body: Value) -> Result<()> {
    let mut b = body;
    b["ref"] = json!(r);
    api_ok("POST", "/todos/set", Some(&b))?;
    Ok(())
}

pub fn todo(args: &[String]) -> Result<()> {
    let sub = args.first().map(String::as_str).unwrap_or("ls");
    let rest = &args[args.len().min(1)..];
    let n = || rest.first().map(String::as_str).context(USAGE);
    ensure()?;
    match sub {
        "ls" | "list" => ls(rest)?,
        "add" => {
            let text = rest.first().filter(|t| !t.starts_with("--")).context(USAGE)?;
            let mut body = json!({"text": text, "page": flag(rest, "--page").unwrap_or("today"), "pane": pane()});
            if let Some(d) = flag(rest, "--due") {
                body["due"] = json!(d);
            }
            let detail = match (flag(rest, "--detail"), flag(rest, "--detail-file")) {
                (Some(src), _) => Some(read_detail(src, false)?),
                (None, Some(f)) => Some(read_detail(f, true)?),
                _ => None,
            };
            if let Some(dt) = &detail {
                body["detail"] = json!(dt);
            }
            let cat = flag(rest, "--cat").or(flag(rest, "--color")).map(category).transpose()?;
            let v = api_ok("POST", "/todos/add", Some(&body))?;
            println!("added T{}", v["n"]);
            if let Some(c) = cat {
                set(&v["n"].to_string(), json!({"color": c}))?;
            }
            if detail.is_none() {
                eprintln!("{}", DETAIL_HINT.replace(" N ", &format!(" {} ", v["n"])));
            }
        }
        "done" => {
            set(n()?, json!({"done": true}))?;
            println!("done {}", n()?);
        }
        "undo" => {
            set(n()?, json!({"done": false}))?;
            println!("reopened {}", n()?);
        }
        "move" => {
            let page = rest.get(1).context(USAGE)?;
            set(n()?, json!({"page": page}))?;
            println!("moved {} to {page}", n()?);
        }
        "due" => {
            let d = rest.get(1).context(USAGE)?;
            set(n()?, json!({"due": if d == "none" { "" } else { d.as_str() }}))?;
            println!("{} due {d}", n()?);
        }
        "cat" | "color" | "colour" => {
            let c = rest.get(1).context(USAGE)?;
            set(n()?, json!({"color": category(c)?}))?;
            println!("{} category {c}", n()?);
        }
        "detail" => {
            let r = n()?;
            let dt = match (rest.get(1).map(String::as_str), flag(rest, "--file")) {
                (_, Some(f)) => read_detail(f, true)?,
                (Some("-"), None) => read_detail("-", false)?,
                _ => bail!("reader todo detail <N> - (markdown on stdin) | --file <md>"),
            };
            set(r, json!({"detail": dt}))?;
            println!("detail set on {r}");
        }
        "sub" => {
            let text = rest.get(1).context(USAGE)?;
            let v = api_ok("POST", "/todos/add", Some(&json!({"text": text, "parent": n()?, "pane": pane()})))?;
            println!("added subtask T{} under {}", v["n"], n()?);
        }
        "note" => {
            let text = rest.get(1).context(USAGE)?;
            api_ok("POST", "/todos/note", Some(&json!({"ref": n()?, "text": text})))?;
            println!("noted on {}", n()?);
        }
        "rm" => {
            set(n()?, json!({"deleted": true}))?;
            println!("removed {}", n()?);
        }
        "show" => {
            let r = n()?;
            let num = r.trim_start_matches(['T', 't', '#']).to_string();
            let v = api_ok("GET", "/todos/local", None)?;
            let t = v["todos"]
                .as_array()
                .and_then(|a| {
                    a.iter()
                        .find(|t| t["id"] == r || (t["n"].as_u64().is_some() && t["n"].as_u64() == num.parse().ok()))
                        .cloned()
                })
                .with_context(|| format!("no todo {r}"))?;
            println!("{}", serde_json::to_string_pretty(&t)?);
        }
        _ => bail!("{USAGE}"),
    }
    Ok(())
}
