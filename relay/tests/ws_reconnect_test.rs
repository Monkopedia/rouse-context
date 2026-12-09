//! A device that opens a second `/ws` while the relay still holds its first
//! one must stay reachable through the new session (#809). Before the fix,
//! the evicted session's cleanup removed the new session's registry entry and
//! `mux_connections` mark by subdomain alone.

mod test_helpers;

use futures_util::StreamExt;
use rouse_relay::api::ws::DeviceIdentity;
use rouse_relay::api::{self, AppState};
use rouse_relay::firestore::DeviceRecord;
use rouse_relay::mux::frame::{Frame, FrameType};
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use test_helpers::*;
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::Message;

fn device_record() -> DeviceRecord {
    let now = SystemTime::now();
    DeviceRecord {
        fcm_token: "tok".to_string(),
        firebase_uid: "uid".to_string(),
        key_thumbprint: None,
        public_key: String::new(),
        key_binding: rouse_relay::firestore::KeyBinding::Bound,
        cert_expires: now + Duration::from_secs(30 * 86400),
        registered_at: now,
        last_seen: Some(now),
        last_rotation: None,
        renewal_nudge_sent: None,
        secret_prefix: None,
        push_kind: Default::default(),
        push_endpoint: String::new(),
        valid_secrets: Vec::new(),
        integration_secrets: std::collections::HashMap::new(),
        retired_secrets: std::collections::HashMap::new(),
        stale_secrets: Vec::new(),
    }
}

async fn serve(subdomain: &str) -> (String, Arc<AppState>) {
    let state = build_test_state(
        Arc::new(MockFirestore::new().with_device(subdomain, device_record())),
        Arc::new(MockFcm::new()),
        Arc::new(MockAcme::new("cert")),
        Arc::new(MockFirebaseAuth::new()),
    );
    let router = api::build_router(state.clone()).layer(axum::Extension(DeviceIdentity {
        subdomain: subdomain.to_string(),
    }));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    (format!("ws://{addr}/ws"), state)
}

async fn wait_for(what: &str, cond: impl Fn() -> bool) {
    tokio::time::timeout(Duration::from_secs(10), async {
        while !cond() {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("timed out waiting for {what}"));
}

#[tokio::test]
async fn reconnect_leaves_new_session_registered() {
    let (url, state) = serve("dev").await;

    let (old_ws, _) = tokio_tungstenite::connect_async(&url).await.unwrap();
    wait_for("first session", || state.session_registry.contains("dev")).await;

    // Second session while the first socket is still open.
    let (mut new_ws, _) = tokio_tungstenite::connect_async(&url).await.unwrap();
    // Wait until the evicted session's loop has ended. It bumps
    // `total_sessions_served` and then runs its registry cleanup in the same
    // poll, with no await between; this test's current-thread runtime only
    // resumes after that poll, so the cleanup has run once we see the count.
    let sessions_served = || {
        state
            .relay_state
            .total_sessions_served
            .load(Ordering::Relaxed)
    };
    wait_for("evicted session cleanup", || sessions_served() >= 1).await;

    assert!(
        state.session_registry.contains("dev"),
        "new live session was unregistered by the evicted one"
    );
    assert!(
        state.relay_state.is_device_online("dev"),
        "new live session's mux_connections mark was removed by the evicted one"
    );

    // A stream opened through the registry must reach the new socket.
    let (mux, stream) = state
        .session_registry
        .try_open_stream("dev")
        .await
        .expect("no session to open a stream on");
    mux.send_frame(Frame {
        frame_type: FrameType::Open,
        stream_id: stream.stream_id,
        payload: Vec::new(),
    })
    .await
    .unwrap();
    let msg = tokio::time::timeout(Duration::from_secs(5), new_ws.next())
        .await
        .expect("no frame on the new socket")
        .unwrap()
        .unwrap();
    let Message::Binary(data) = msg else {
        panic!("expected binary frame, got {msg:?}");
    };
    assert_eq!(Frame::decode(&data).unwrap().frame_type, FrameType::Open);
    drop(stream);

    // Closing the stale socket must not disturb the new session either.
    drop(old_ws);
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert!(state.session_registry.contains("dev"));
    assert!(state.relay_state.is_device_online("dev"));

    // The new session still cleans up after itself.
    new_ws.close(None).await.unwrap();
    wait_for("new session cleanup", || {
        !state.session_registry.contains("dev") && !state.relay_state.is_device_online("dev")
    })
    .await;
}
