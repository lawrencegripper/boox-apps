//! JNI bridge for xyz.gripdev.reader.Tunnel: the tablet's iroh client to the hub.
use anyhow::{Context, Result};
use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use reader_core::iroh::endpoint::Connection;
use reader_core::iroh::{Endpoint, EndpointAddr, EndpointId, RelayUrl};
use reader_core::{ALPN, Request};
use std::path::Path;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;
use tokio::runtime::Runtime;

static RT: OnceLock<Runtime> = OnceLock::new();
static EP: Mutex<Option<Endpoint>> = Mutex::new(None);
static CONN: tokio::sync::Mutex<Option<(EndpointId, Connection)>> = tokio::sync::Mutex::const_new(None);

fn rt() -> &'static Runtime {
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("tokio runtime")
    })
}

fn start(key_path: &str) -> Result<String> {
    if let Some(ep) = EP.lock().unwrap().as_ref() {
        return Ok(ep.id().to_string());
    }
    let key = reader_core::load_or_create_key(Path::new(key_path))?;
    let ep = rt().block_on(reader_core::bind(key, false))?;
    let id = ep.id().to_string();
    *EP.lock().unwrap() = Some(ep);
    Ok(id)
}

async fn connection(hub: EndpointId, relay: Option<RelayUrl>) -> Result<Connection> {
    let mut cached = CONN.lock().await;
    if let Some((id, conn)) = cached.as_ref()
        && *id == hub
        && conn.close_reason().is_none()
    {
        return Ok(conn.clone());
    }
    let ep = EP.lock().unwrap().clone().context("tunnel not started")?;
    // dialing by id alone sometimes finds no address; the hub's home relay always works as a starting point
    let addr = match relay {
        Some(url) => EndpointAddr::new(hub).with_relay_url(url),
        None => EndpointAddr::new(hub),
    };
    let conn = ep.connect(addr, ALPN).await?;
    *cached = Some((hub, conn.clone()));
    Ok(conn)
}

async fn forget(hub: EndpointId) {
    let mut cached = CONN.lock().await;
    if cached.as_ref().is_some_and(|(id, _)| *id == hub) {
        *cached = None;
    }
}

fn call(hub: &str, relay: &str, request: &str, timeout_ms: i32) -> Result<String> {
    let hub = reader_core::parse_id(hub)?;
    let relay = match relay.trim() {
        "" => None,
        r => Some(r.parse::<RelayUrl>().context("bad relay url")?),
    };
    let req: Request = serde_json::from_str(request)?;
    rt().block_on(async {
        let run = async {
            let conn = connection(hub, relay).await?;
            reader_core::call(&conn, &req).await
        };
        match tokio::time::timeout(Duration::from_millis(timeout_ms.max(1000) as u64), run).await {
            Ok(Ok(resp)) => Ok(serde_json::to_string(&resp)?),
            Ok(Err(e)) => {
                forget(hub).await;
                Err(e)
            }
            Err(_) => anyhow::bail!("timed out after {timeout_ms} ms"),
        }
    })
}

fn stop() {
    if let Some(ep) = EP.lock().unwrap().take() {
        rt().block_on(async {
            *CONN.lock().await = None;
            ep.close().await;
        });
    }
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn out(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn error_json(e: anyhow::Error) -> String {
    serde_json::json!({ "status": 0, "body": format!("{e:#}") }).to_string()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_xyz_gripdev_reader_Tunnel_start(mut env: JNIEnv, _: JClass, key_path: JString) -> jstring {
    let path = jstr(&mut env, &key_path);
    let s = start(&path).unwrap_or_else(|e| format!("error: {e:#}"));
    out(&mut env, s)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_xyz_gripdev_reader_Tunnel_call(
    mut env: JNIEnv,
    _: JClass,
    hub: JString,
    relay: JString,
    request: JString,
    timeout_ms: jint,
) -> jstring {
    let hub = jstr(&mut env, &hub);
    let relay = jstr(&mut env, &relay);
    let request = jstr(&mut env, &request);
    let s = call(&hub, &relay, &request, timeout_ms).unwrap_or_else(error_json);
    out(&mut env, s)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_xyz_gripdev_reader_Tunnel_verifyHub(
    mut env: JNIEnv,
    _: JClass,
    hub: JString,
    nonce: JString,
    sig: JString,
) -> jni::sys::jboolean {
    let hub = jstr(&mut env, &hub);
    let nonce = jstr(&mut env, &nonce);
    let sig = jstr(&mut env, &sig);
    let ok = reader_core::parse_id(&hub)
        .map(|id| reader_core::verify_hello(&id, &nonce, &sig))
        .unwrap_or(false);
    ok as jni::sys::jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_xyz_gripdev_reader_Tunnel_stop(_env: JNIEnv, _: JClass) {
    stop();
}
