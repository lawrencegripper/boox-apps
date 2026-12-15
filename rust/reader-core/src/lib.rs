//! Identity keys and request framing shared by the hub and the tablet.
use anyhow::{Context, Result, bail};
use iroh::endpoint::{Connection, RecvStream, SendStream, presets};
use iroh::{Endpoint, EndpointId, SecretKey};
use serde::{Deserialize, Serialize};
use std::io::Write;
use std::path::Path;
use std::str::FromStr;

pub use iroh;

/// Application close code a hub uses for a peer that is not, or no longer, paired.
pub const CLOSE_NOT_PAIRED: u32 = 401;

pub const ALPN: &[u8] = b"reader/1";
const MAX_FRAME: usize = 16 * 1024 * 1024;
const HELLO: &[u8] = b"reader-hello/1:";

/// One API call. Same method/path/body as the hub's local HTTP contract.
#[derive(Serialize, Deserialize, Debug, Clone, Default)]
pub struct Request {
    pub method: String,
    pub path: String,
    #[serde(default)]
    pub token: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<String>,
    /// W3C trace context of the caller's span, so the hub continues the same trace.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub traceparent: Option<String>,
}

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct Response {
    pub status: u16,
    pub body: String,
}

pub fn load_or_create_key(path: &Path) -> Result<SecretKey> {
    if let Ok(bytes) = std::fs::read(path) {
        let arr: [u8; 32] = bytes.as_slice().try_into().context("key file is not 32 bytes")?;
        return Ok(SecretKey::from_bytes(&arr));
    }
    let key = SecretKey::generate();
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let mut f = open_private(path)?;
    f.write_all(&key.to_bytes())?;
    Ok(key)
}

#[cfg(unix)]
fn open_private(path: &Path) -> Result<std::fs::File> {
    use std::os::unix::fs::OpenOptionsExt;
    Ok(std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(path)?)
}

/// The hub's answer to a tablet nonce: proves it holds the key behind its endpoint id before the tablet sends its token.
pub fn sign_hello(key: &SecretKey, nonce: &str) -> String {
    let msg = [HELLO, nonce.as_bytes()].concat();
    key.sign(&msg).to_bytes().iter().map(|b| format!("{b:02x}")).collect()
}

pub fn verify_hello(hub: &EndpointId, nonce: &str, sig_hex: &str) -> bool {
    let Some(bytes) = (0..sig_hex.len())
        .step_by(2)
        .map(|i| sig_hex.get(i..i + 2).and_then(|h| u8::from_str_radix(h, 16).ok()))
        .collect::<Option<Vec<u8>>>()
    else {
        return false;
    };
    let Ok(arr) = <[u8; 64]>::try_from(bytes.as_slice()) else {
        return false;
    };
    let msg = [HELLO, nonce.as_bytes()].concat();
    hub.verify(&msg, &iroh::Signature::from_bytes(&arr)).is_ok()
}

/// Short code shown on both screens during pairing.
pub fn fingerprint(id: &EndpointId) -> String {
    let hex: String = id.as_bytes().iter().take(4).map(|b| format!("{b:02X}")).collect();
    format!("{}-{}", &hex[..4], &hex[4..])
}

pub fn parse_id(s: &str) -> Result<EndpointId> {
    EndpointId::from_str(s.trim()).context("bad endpoint id")
}

/// `accept` registers the reader ALPN so the endpoint can take incoming connections.
pub async fn bind(key: SecretKey, accept: bool) -> Result<Endpoint> {
    let mut b = Endpoint::builder(presets::N0).secret_key(key);
    if accept {
        b = b.alpns(vec![ALPN.to_vec()]);
    }
    Ok(b.bind().await?)
}

async fn write_frame(s: &mut SendStream, data: &[u8]) -> Result<()> {
    s.write_all(&(data.len() as u32).to_be_bytes()).await?;
    s.write_all(data).await?;
    Ok(())
}

async fn read_frame(r: &mut RecvStream) -> Result<Vec<u8>> {
    let mut len = [0u8; 4];
    r.read_exact(&mut len).await?;
    let n = u32::from_be_bytes(len) as usize;
    if n > MAX_FRAME {
        bail!("frame of {n} bytes exceeds limit");
    }
    let mut buf = vec![0u8; n];
    r.read_exact(&mut buf).await?;
    Ok(buf)
}

/// One request per bi-stream, so a long-poll never blocks other calls on the same connection.
pub async fn call(conn: &Connection, req: &Request) -> Result<Response> {
    let res = async {
        let (mut send, mut recv) = conn.open_bi().await?;
        write_frame(&mut send, &serde_json::to_vec(req)?).await?;
        send.finish()?;
        Ok::<_, anyhow::Error>(serde_json::from_slice(&read_frame(&mut recv).await?)?)
    }
    .await;
    match res {
        Err(_) if closed_not_paired(conn) => Ok(Response {
            status: 401,
            body: r#"{"error":"device not paired"}"#.into(),
        }),
        r => r,
    }
}

/// The hub closed this connection because the peer is unpaired or was revoked.
pub fn closed_not_paired(conn: &Connection) -> bool {
    matches!(conn.close_reason(), Some(iroh::endpoint::ConnectionError::ApplicationClosed(c)) if u64::from(c.error_code) == CLOSE_NOT_PAIRED as u64)
}

/// Serves every bi-stream on `conn` with `handler` until the connection closes.
pub async fn serve<F, Fut>(conn: Connection, handler: F)
where
    F: Fn(EndpointId, Request) -> Fut + Clone + Send + Sync + 'static,
    Fut: std::future::Future<Output = Response> + Send,
{
    let peer = conn.remote_id();
    while let Ok((mut send, mut recv)) = conn.accept_bi().await {
        let handler = handler.clone();
        tokio::spawn(async move {
            let resp = match read_frame(&mut recv).await.and_then(|b| Ok(serde_json::from_slice::<Request>(&b)?)) {
                Ok(req) => handler(peer, req).await,
                Err(e) => Response {
                    status: 400,
                    body: e.to_string(),
                },
            };
            if let Ok(bytes) = serde_json::to_vec(&resp) {
                let _ = write_frame(&mut send, &bytes).await;
                let _ = send.finish();
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hello_signature_binds_key_and_nonce() {
        let key = SecretKey::generate();
        let sig = sign_hello(&key, "abc123");
        assert!(verify_hello(&key.public(), "abc123", &sig));
        assert!(!verify_hello(&key.public(), "abc124", &sig));
        assert!(!verify_hello(&SecretKey::generate().public(), "abc123", &sig));
        assert!(!verify_hello(&key.public(), "abc123", "zz"));
    }

    #[tokio::test]
    async fn request_round_trip_over_iroh() -> Result<()> {
        let server = bind(SecretKey::generate(), true).await?;
        let client = bind(SecretKey::generate(), false).await?;
        let addr = server.addr();
        let srv = server.clone();
        tokio::spawn(async move {
            while let Some(inc) = srv.accept().await {
                if let Ok(conn) = inc.await {
                    tokio::spawn(serve(conn, |peer, req: Request| async move {
                        Response {
                            status: 200,
                            body: format!("{} {} {}", fingerprint(&peer), req.method, req.path),
                        }
                    }));
                }
            }
        });
        let conn = client.connect(addr, ALPN).await?;
        let resp = call(
            &conn,
            &Request {
                method: "GET".into(),
                path: "/docs".into(),
                ..Default::default()
            },
        )
        .await?;
        assert_eq!(resp.status, 200);
        assert_eq!(resp.body, format!("{} GET /docs", fingerprint(&client.id())));
        Ok(())
    }
}
