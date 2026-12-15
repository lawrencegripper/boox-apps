//! Checks a doc against skill/WRITING.md before it reaches the tablet.
use serde_json::Value;
use std::path::Path;

const PAGE_LINES: usize = 65;
const BODY_CHARS: usize = 88;
const MAX_IMAGE: u64 = 4 * 1024 * 1024;

#[derive(PartialEq, Eq, Clone, Copy, Debug)]
pub enum Severity {
    Warn,
    Error,
}

#[derive(Debug)]
pub struct Finding {
    pub line: usize,
    pub severity: Severity,
    pub msg: String,
    pub hint: String,
}

impl Finding {
    pub fn render(&self, file: &str) -> String {
        let sev = if self.severity == Severity::Error { "error" } else { "warn" };
        format!("{file}:{}: {sev}: {} (fix: {})", self.line, self.msg, self.hint)
    }
}

fn warn(line: usize, msg: impl Into<String>, hint: impl Into<String>) -> Finding {
    Finding {
        line,
        severity: Severity::Warn,
        msg: msg.into(),
        hint: hint.into(),
    }
}

fn error(line: usize, msg: impl Into<String>, hint: impl Into<String>) -> Finding {
    Finding {
        line,
        severity: Severity::Error,
        msg: msg.into(),
        hint: hint.into(),
    }
}

pub fn lint(md: &str, base: &Path) -> Vec<Finding> {
    let lines: Vec<&str> = md.lines().collect();
    let mut out = vec![];
    check_details(&lines, &mut out);
    let mut i = 0;
    while i < lines.len() {
        let l = lines[i];
        let n = i + 1;
        if let Some(info) = l.trim_start().strip_prefix("```") {
            let start = n;
            let mut body = vec![];
            i += 1;
            while i < lines.len() && !lines[i].trim_start().starts_with("```") {
                body.push(lines[i]);
                i += 1;
            }
            i += 1;
            if info.trim() == "chart" {
                check_chart(&body.join("\n"), start, &mut out);
            } else {
                check_code(&body, start, &mut out);
            }
            continue;
        }
        if l.trim_start().starts_with('|') {
            let start = n;
            let mut rows = vec![];
            while i < lines.len() && lines[i].trim_start().starts_with('|') {
                rows.push(lines[i]);
                i += 1;
            }
            check_table(&rows, start, &mut out);
            continue;
        }
        if l.starts_with("####") {
            out.push(warn(
                n,
                "heading deeper than ###",
                "use ## or ### so the section stands out on the page",
            ));
        }
        if !l.trim().is_empty() && !l.starts_with('#') {
            let start = n;
            let mut chars = 0;
            while i < lines.len()
                && !lines[i].trim().is_empty()
                && !lines[i].trim_start().starts_with("```")
                && !lines[i].trim_start().starts_with('|')
            {
                check_images(lines[i], i + 1, base, &mut out);
                chars += lines[i].chars().count() + 1;
                i += 1;
            }
            let est = chars.div_ceil(BODY_CHARS);
            if est > PAGE_LINES {
                out.push(warn(
                    start,
                    format!("paragraph is about {est} lines, longer than a page ({PAGE_LINES})"),
                    "split it into shorter paragraphs or a list",
                ));
            }
            continue;
        }
        i += 1;
    }
    out
}

fn check_details(lines: &[&str], out: &mut Vec<Finding>) {
    let mut fence = false;
    let mut open: Vec<usize> = vec![];
    for (k, l) in lines.iter().enumerate() {
        let t = l.trim_start();
        if t.starts_with("```") {
            fence = !fence;
        }
        if fence {
            continue;
        }
        if t.starts_with("<details") {
            open.push(k + 1);
            if !lines[k..lines.len().min(k + 3)].iter().any(|x| x.contains("<summary>")) {
                out.push(warn(
                    k + 1,
                    "<details> without a <summary>",
                    "add <summary>what is inside</summary> so the folded row says what it hides",
                ));
            }
        } else if t.starts_with("</details") && open.pop().is_none() {
            out.push(error(
                k + 1,
                "</details> with no matching <details>",
                "remove it or add the opening tag",
            ));
        }
    }
    for n in open {
        out.push(error(
            n,
            "<details> is never closed",
            "add </details> on its own line after the hidden content",
        ));
    }
}

fn check_code(body: &[&str], start: usize, out: &mut Vec<Finding>) {
    let (widest_at, widest) = body
        .iter()
        .enumerate()
        .map(|(k, l)| (k, l.chars().count()))
        .max_by_key(|(_, w)| *w)
        .unwrap_or((0, 0));
    if widest > 120 {
        out.push(error(
            start + 1 + widest_at,
            format!("code line is {widest} columns; over 120 wraps and breaks the drawing"),
            "redraw it under 80 columns, or split it into several blocks",
        ));
    } else if widest > 80 {
        out.push(warn(
            start + 1 + widest_at,
            format!("code line is {widest} columns; the block shrinks to fit"),
            "keep diagrams under 80 columns to stay at full size",
        ));
    }
    if body.len() > PAGE_LINES {
        out.push(warn(
            start,
            format!("code block is {} lines, longer than a page ({PAGE_LINES})", body.len()),
            "split it into blocks that each fit a page",
        ));
    }
}

fn cells(row: &str) -> Vec<String> {
    row.trim().trim_matches('|').split('|').map(|c| c.trim().to_string()).collect()
}

fn check_table(rows: &[&str], start: usize, out: &mut Vec<Finding>) {
    let cols = rows.first().map(|r| cells(r).len()).unwrap_or(0);
    if cols > 4 {
        out.push(warn(
            start,
            format!("table has {cols} columns; 4 fit with notes shown, 6 with notes hidden"),
            "drop or merge columns, or split the table",
        ));
    }
    let per_cell = BODY_CHARS / cols.max(1);
    let est: usize = rows
        .iter()
        .filter(|r| !r.chars().all(|c| matches!(c, '|' | '-' | ':' | ' ')))
        .map(|r| {
            cells(r)
                .iter()
                .map(|c| c.chars().count().div_ceil(per_cell.max(1)))
                .max()
                .unwrap_or(1)
                .max(1)
        })
        .sum();
    if est > PAGE_LINES {
        out.push(warn(
            start,
            format!("table is about {est} lines, longer than a page ({PAGE_LINES})"),
            "split it into tables that each fit a page",
        ));
    }
}

fn check_images(line: &str, n: usize, base: &Path, out: &mut Vec<Finding>) {
    let re = regex::Regex::new(r#"!\[[^\]]*\]\(\s*([^)\s]+)(?:\s+"[^"]*")?\s*\)"#).expect("valid regex");
    for c in re.captures_iter(line) {
        let url = &c[1];
        if url.starts_with("data:") {
            continue;
        }
        if url.contains("://") {
            out.push(warn(
                n,
                format!("{url} is remote and is not fetched"),
                "save the image next to the doc and link it by relative path",
            ));
            continue;
        }
        let path = base.join(url);
        let ext = path.extension().and_then(|e| e.to_str()).unwrap_or("").to_ascii_lowercase();
        if !matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "webp" | "gif" | "svg") {
            out.push(error(
                n,
                format!("{url}: unsupported image type .{ext}"),
                "use png, jpg, webp, gif or svg",
            ));
        } else if !path.is_file() {
            out.push(error(n, format!("{url} does not exist"), "check the path is relative to the doc"));
        } else if std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0) > MAX_IMAGE {
            out.push(error(
                n,
                format!("{url} is over 4 MB and will not be shipped"),
                "resize or compress it",
            ));
        }
    }
}

fn check_chart(src: &str, start: usize, out: &mut Vec<Finding>) {
    let v: Value = match serde_json::from_str(src) {
        Ok(v) => v,
        Err(e) => {
            out.push(error(
                start + e.line(),
                format!("chart JSON does not parse: {e}"),
                "fix the JSON; the tablet shows an error line in its place",
            ));
            return;
        }
    };
    let arr = |k: &str| v.get(k).and_then(|x| x.as_array()).cloned();
    match v.get("type").and_then(|t| t.as_str()) {
        Some("stats") => match arr("items") {
            None => out.push(error(start, "stats chart has no items", "add items with label and value")),
            Some(items) => {
                for (k, it) in items.iter().enumerate() {
                    if it.get("label").and_then(|x| x.as_str()).is_none() || it.get("value").is_none() {
                        out.push(error(
                            start,
                            format!("stats item {} needs label and value", k + 1),
                            "give every tile a label and a pre-formatted value",
                        ));
                    }
                    let len = |key: &str| it.get(key).and_then(|x| x.as_str()).map_or(0, |s| s.chars().count());
                    if len("label") > 24 {
                        out.push(warn(
                            start,
                            format!(
                                "stats item {} label is {} chars; tiles fit about 24 on two lines",
                                k + 1,
                                len("label")
                            ),
                            "shorten the label; put detail in the text below",
                        ));
                    }
                    if len("unit") > 6 {
                        out.push(warn(
                            start,
                            format!("stats item {} unit is {} chars; it drops below the number", k + 1, len("unit")),
                            "keep units short (/s, ms, VMs); move qualifiers like est. or ranges into delta or the text",
                        ));
                    }
                }
                if items.len() > 8 {
                    out.push(warn(
                        start,
                        format!("{} stat tiles; more than 8 crowd the page", items.len()),
                        "keep the headline numbers, move the rest to a table",
                    ));
                }
            }
        },
        Some(kind @ ("bar" | "line")) => {
            let key = if kind == "bar" { "labels" } else { "x" };
            let Some(labels) = arr(key) else {
                out.push(error(start, format!("{kind} chart has no {key}"), format!("add a {key} array")));
                return;
            };
            let Some(series) = arr("series") else {
                out.push(error(start, format!("{kind} chart has no series"), "add series: [{name, values}]"));
                return;
            };
            for s in &series {
                let name = s.get("name").and_then(|x| x.as_str()).unwrap_or("?");
                let len = s.get("values").and_then(|x| x.as_array()).map(|a| a.len());
                if len != Some(labels.len()) {
                    out.push(error(
                        start,
                        format!(
                            "series \"{name}\" has {} values but there are {} {key}",
                            len.unwrap_or(0),
                            labels.len()
                        ),
                        format!("give each series one value per {key} entry"),
                    ));
                }
            }
            if v.get("unit").and_then(|x| x.as_str()).is_none_or(|u| u.is_empty()) {
                out.push(warn(
                    start,
                    format!("{kind} chart has no unit"),
                    "add \"unit\" so the numbers can be read",
                ));
            }
            if series.len() > 4 {
                out.push(warn(
                    start,
                    format!("{} series; more than 4 can't be told apart on e-ink", series.len()),
                    "drop series or split the chart",
                ));
            }
            let cap = if kind == "bar" { 12 } else { 60 };
            if labels.len() > cap {
                out.push(warn(
                    start,
                    format!("{} {key}; more than {cap} crowd the chart", labels.len()),
                    "aggregate or split the chart",
                ));
            }
        }
        Some(other) => out.push(error(start, format!("unknown chart type \"{other}\""), "use stats, bar or line")),
        None => out.push(error(start, "chart has no type", "add \"type\": stats, bar or line")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sev(md: &str) -> Vec<(usize, Severity)> {
        lint(md, Path::new("/nonexistent")).iter().map(|f| (f.line, f.severity)).collect()
    }

    #[test]
    fn checks_details_pairs() {
        assert!(sev("<details>\n<summary>Query</summary>\n\n```sql\nselect 1\n```\n</details>\n").is_empty());
        assert_eq!(sev("<details>\n<summary>Query</summary>\ntext\n")[0].1, Severity::Error);
        assert_eq!(sev("<details>\ntext\n</details>\n")[0].1, Severity::Warn);
    }

    #[test]
    fn flags_the_writing_guide_limits() {
        let wide = format!("```\n{}\n```\n", "x".repeat(130));
        assert_eq!(sev(&wide), vec![(2, Severity::Error)]);
        assert_eq!(sev(&format!("```\n{}\n```\n", "x".repeat(90))), vec![(2, Severity::Warn)]);
        assert_eq!(
            sev("| a | b | c | d | e |\n|---|---|---|---|---|\n| 1 | 2 | 3 | 4 | 5 |\n"),
            vec![(1, Severity::Warn)]
        );
        assert_eq!(sev("```chart\n{\"type\": \"bar\",\n}\n```\n")[0].1, Severity::Error);
        assert_eq!(
            sev("```chart\n{\"type\":\"bar\",\"unit\":\"s\",\"labels\":[\"a\",\"b\"],\"series\":[{\"name\":\"x\",\"values\":[1]}]}\n```\n"),
            vec![(1, Severity::Error)]
        );
        assert_eq!(sev("See ![d](missing.png) here.\n"), vec![(1, Severity::Error)]);
        assert_eq!(sev("#### Deep\n"), vec![(1, Severity::Warn)]);
        assert!(sev("# Fine\n\nShort paragraph.\n").is_empty());
    }
}
