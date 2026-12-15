//! Tests for `peek_client_hello` (#937): the relay must route on the WHOLE
//! first TLS record, even when the ClientHello arrives in several TCP
//! segments. Since 1.1.0 the app offers X25519MLKEM768, whose 1,184-byte key
//! share pushes the hello past a typical single segment.

use rouse_relay::router::{peek_client_hello, route_connection};
use rouse_relay::sni::RouteDecision;
use rustls::crypto::{aws_lc_rs, CryptoProvider};
use rustls::pki_types::ServerName;
use rustls::NamedGroup;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpListener, TcpStream};

const RELAY_HOST: &str = "relay.rousecontext.com";
const DEVICE_SNI: &str = "brave-falcon.cool-penguin.rousecontext.com";

/// A real ClientHello from rustls/aws-lc-rs offering X25519MLKEM768 first,
/// i.e. carrying both the ML-KEM-768 hybrid and the X25519 key shares.
fn pq_client_hello(sni: &str) -> Vec<u8> {
    let provider = Arc::new(CryptoProvider {
        kx_groups: vec![
            aws_lc_rs::kx_group::X25519MLKEM768,
            aws_lc_rs::kx_group::X25519,
        ],
        ..aws_lc_rs::default_provider()
    });
    let config = rustls::ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_root_certificates(rustls::RootCertStore::empty())
        .with_no_client_auth();
    assert_eq!(
        config.crypto_provider().kx_groups[0].name(),
        NamedGroup::X25519MLKEM768
    );
    let mut conn = rustls::ClientConnection::new(
        Arc::new(config),
        ServerName::try_from(sni.to_string()).unwrap(),
    )
    .unwrap();
    let mut hello = Vec::new();
    while conn.wants_write() {
        conn.write_tls(&mut hello).unwrap();
    }
    hello
}

/// Append a `padding` extension (type 0x0015) of `extra` bytes to a
/// single-record ClientHello, fixing up the record, handshake and extensions
/// length fields.
fn pad_client_hello(hello: &[u8], extra: usize) -> Vec<u8> {
    let mut out = hello.to_vec();
    let add = 4 + extra;
    let bump16 = |buf: &mut [u8], at: usize| {
        let v = u16::from_be_bytes([buf[at], buf[at + 1]]) as usize + add;
        buf[at..at + 2].copy_from_slice(&(v as u16).to_be_bytes());
    };
    // Record length.
    bump16(&mut out, 3);
    // Handshake length (24-bit).
    let hs = ((out[6] as usize) << 16 | (out[7] as usize) << 8 | out[8] as usize) + add;
    out[6..9].copy_from_slice(&(hs as u32).to_be_bytes()[1..]);
    // Walk to the extensions length: 9 (headers) + version(2) + random(32).
    let mut pos = 9 + 34;
    pos += 1 + out[pos] as usize; // session id
    pos += 2 + u16::from_be_bytes([out[pos], out[pos + 1]]) as usize; // cipher suites
    pos += 1 + out[pos] as usize; // compression methods
    bump16(&mut out, pos);
    out.extend_from_slice(&[0x00, 0x15]);
    out.extend_from_slice(&(extra as u16).to_be_bytes());
    out.extend(std::iter::repeat_n(0u8, extra));
    out
}

async fn tcp_pair() -> (TcpStream, TcpStream) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let (client, accepted) = tokio::join!(TcpStream::connect(addr), listener.accept());
    let client = client.unwrap();
    client.set_nodelay(true).unwrap();
    (client, accepted.unwrap().0)
}

fn device_route() -> RouteDecision {
    RouteDecision::DevicePassthrough {
        subdomain: "cool-penguin".to_string(),
        integration_secret: "brave-falcon".to_string(),
    }
}

/// 1460 is the largest IPv4 MSS on a 1500-byte MTU (less with TCP timestamps
/// or on cellular links), so a hello above it cannot fit in one segment.
const MAX_ETHERNET_MSS: usize = 1460;

#[test]
fn real_pq_client_hello_is_larger_than_one_segment() {
    let hello = pq_client_hello(DEVICE_SNI);
    println!(
        "rustls/aws-lc-rs X25519MLKEM768 ClientHello: {} bytes",
        hello.len()
    );
    assert!(
        hello.len() > MAX_ETHERNET_MSS,
        "hello was only {} bytes",
        hello.len()
    );
}

#[tokio::test]
async fn pq_client_hello_split_across_two_segments_routes() {
    let hello = pq_client_hello(DEVICE_SNI);
    let (mut client, server) = tcp_pair().await;

    let (first, rest) = hello.split_at(1000);
    let first = first.to_vec();
    let rest = rest.to_vec();
    let writer = tokio::spawn(async move {
        client.write_all(&first).await.unwrap();
        tokio::time::sleep(Duration::from_millis(200)).await;
        client.write_all(&rest).await.unwrap();
        client
    });

    let peeked = peek_client_hello(&server, Duration::from_secs(5))
        .await
        .unwrap();
    let _client = writer.await.unwrap();

    assert_eq!(peeked.len(), hello.len());
    assert_eq!(route_connection(&peeked, RELAY_HOST), device_route());
}

#[tokio::test]
async fn client_hello_larger_than_4k_routes() {
    let hello = pad_client_hello(&pq_client_hello(DEVICE_SNI), 6000);
    let (mut client, server) = tcp_pair().await;
    client.write_all(&hello).await.unwrap();

    let peeked = peek_client_hello(&server, Duration::from_secs(5))
        .await
        .unwrap();

    assert_eq!(peeked.len(), hello.len());
    assert_eq!(route_connection(&peeked, RELAY_HOST), device_route());
}

#[tokio::test]
async fn stalled_partial_client_hello_rejects_after_timeout() {
    let hello = pq_client_hello(DEVICE_SNI);
    let (mut client, server) = tcp_pair().await;
    // Send only part of the record, then stall (keep the socket open).
    client.write_all(&hello[..1000]).await.unwrap();

    let timeout = Duration::from_millis(300);
    let start = Instant::now();
    let peeked = peek_client_hello(&server, timeout).await.unwrap();
    let elapsed = start.elapsed();

    assert!(elapsed >= timeout, "gave up after only {elapsed:?}");
    assert!(
        elapsed < timeout + Duration::from_secs(1),
        "hung for {elapsed:?}"
    );
    assert_eq!(peeked.len(), 1000);
    assert_eq!(route_connection(&peeked, RELAY_HOST), RouteDecision::Reject);
    drop(client);
}

#[tokio::test]
async fn oversize_record_length_rejects_without_waiting() {
    // record_len 0x4001 = 16385, one byte over the TLS plaintext maximum.
    let mut record = vec![0x16, 0x03, 0x01, 0x40, 0x01];
    record.extend(std::iter::repeat_n(0u8, 0x4001));
    let (mut client, server) = tcp_pair().await;
    client.write_all(&record).await.unwrap();

    let start = Instant::now();
    let peeked = peek_client_hello(&server, Duration::from_secs(5))
        .await
        .unwrap();

    assert!(start.elapsed() < Duration::from_secs(1));
    assert_eq!(route_connection(&peeked, RELAY_HOST), RouteDecision::Reject);
    drop(client);
}

#[tokio::test]
async fn non_tls_first_byte_returns_immediately() {
    let (mut client, server) = tcp_pair().await;
    client.write_all(b"GET / HTTP/1.1\r\n").await.unwrap();

    let start = Instant::now();
    let peeked = peek_client_hello(&server, Duration::from_secs(5))
        .await
        .unwrap();

    assert!(start.elapsed() < Duration::from_secs(1));
    assert!(peeked.starts_with(b"GET "));
    assert_eq!(route_connection(&peeked, RELAY_HOST), RouteDecision::Reject);
    drop(client);
}

#[tokio::test]
async fn single_segment_client_hello_still_routes() {
    let hello = pq_client_hello(RELAY_HOST);
    let (mut client, server) = tcp_pair().await;
    client.write_all(&hello).await.unwrap();

    let peeked = peek_client_hello(&server, Duration::from_secs(5))
        .await
        .unwrap();

    assert_eq!(peeked.len(), hello.len());
    assert_eq!(
        route_connection(&peeked, RELAY_HOST),
        RouteDecision::RelayApi
    );
    drop(client);
}
