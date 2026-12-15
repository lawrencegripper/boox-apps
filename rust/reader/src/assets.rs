use anyhow::Result;
use base64::Engine;
use std::path::Path;
use std::process::Command;

const MAX_IMAGE: usize = 4 * 1024 * 1024;

/// Inlines local images as data URIs so a doc version carries its own pictures over HTTP and iroh.
/// SVG is rasterised with rsvg-convert; remote and missing images are left as links and reported.
pub fn inline_images(md: &str, base: &Path) -> Result<(String, Vec<String>)> {
    let re = regex::Regex::new(r#"!\[([^\]]*)\]\(\s*([^)\s]+)(?:\s+"[^"]*")?\s*\)"#)?;
    let mut warnings = Vec::new();
    let out = re.replace_all(md, |c: &regex::Captures| {
        let (alt, url) = (&c[1], &c[2]);
        if url.starts_with("data:") || url.contains("://") {
            if url.contains("://") {
                warnings.push(format!("{url}: remote images are not fetched; save it next to the doc"));
            }
            return c[0].to_string();
        }
        match encode(&base.join(url)) {
            Ok(uri) => format!("![{alt}]({uri})"),
            Err(e) => {
                warnings.push(format!("{url}: {e}"));
                c[0].to_string()
            }
        }
    });
    Ok((out.into_owned(), warnings))
}

fn encode(path: &Path) -> Result<String> {
    let ext = path.extension().and_then(|e| e.to_str()).unwrap_or("").to_ascii_lowercase();
    let (mime, bytes) = match ext.as_str() {
        "png" => ("image/png", std::fs::read(path)?),
        "jpg" | "jpeg" => ("image/jpeg", std::fs::read(path)?),
        "webp" => ("image/webp", std::fs::read(path)?),
        "gif" => ("image/gif", std::fs::read(path)?),
        "svg" => ("image/png", rasterise(path)?),
        _ => anyhow::bail!("unsupported image type .{ext} (png, jpg, webp, gif, svg)"),
    };
    anyhow::ensure!(
        bytes.len() <= MAX_IMAGE,
        "image is {} KB, keep images under {} KB",
        bytes.len() / 1024,
        MAX_IMAGE / 1024
    );
    Ok(format!(
        "data:{mime};base64,{}",
        base64::engine::general_purpose::STANDARD.encode(bytes)
    ))
}

// 1600 px wide covers the full text column at the tablet's 300 dpi
fn rasterise(svg: &Path) -> Result<Vec<u8>> {
    let out = Command::new("rsvg-convert")
        .args(["-w", "1600", "--background-color", "white"])
        .arg(svg)
        .output()
        .map_err(|e| anyhow::anyhow!("rsvg-convert not available ({e})"))?;
    anyhow::ensure!(
        out.status.success(),
        "rsvg-convert failed: {}",
        String::from_utf8_lossy(&out.stderr).trim()
    );
    Ok(out.stdout)
}
