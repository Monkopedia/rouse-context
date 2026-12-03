//! GET /provider-blocklist -- blocked third-party provider signing certs (#852).
//!
//! Public and parameterless: the app downloads the whole list and checks it
//! locally, so a request carries nothing about the phone's installed apps.
//! See [`crate::provider_blocklist`] for the file format.

use axum::extract::State;
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use std::sync::Arc;

use crate::api::{ApiError, AppState};

pub async fn handle_provider_blocklist(State(state): State<Arc<AppState>>) -> Response {
    if !state.config.provider_blocklist.enabled {
        return ApiError::not_found("provider blocklist is disabled on this relay").into_response();
    }
    match crate::provider_blocklist::load(&state.config.provider_blocklist.path).await {
        Ok(list) => {
            let etag = format!("\"{}\"", list.version);
            (StatusCode::OK, [(header::ETAG, etag)], Json(list)).into_response()
        }
        Err(e) => {
            tracing::error!(
                path = %state.config.provider_blocklist.path,
                error = %e,
                "provider blocklist file unreadable; serving 500 so apps keep their last good copy"
            );
            ApiError::internal("provider blocklist unavailable").into_response()
        }
    }
}
