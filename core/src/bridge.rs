//! Optional local relay. The default path is direct https from the app. A
//! relay is only used when the user explicitly supplies a URL that is either
//! loopback (an app-owned service) or an https host they control. Public CORS
//! relays are rejected by construction: a relay sees every requested URL.

use crate::error::{CoreError, Result};
use crate::sanitize::valid_host;
use std::net::IpAddr;
use url::Url;

/// Validate a relay base URL. Accepted:
///   http://127.0.0.1:PORT/...   (app-owned local service)
///   https://user-controlled-host/...
/// Rejected: any other http host, IP literal on https, userinfo, public CORS
/// relay patterns, and credentials.
pub fn validate_bridge_url(raw: &str) -> Result<String> {
    let url = Url::parse(raw).map_err(|e| CoreError::PluginInvalid(format!("bridge url: {e}")))?;
    if !url.username().is_empty() || url.password().is_some() {
        return Err(CoreError::CapabilityDenied(
            "credentials in bridge url".into(),
        ));
    }
    let host = url.host_str().unwrap_or("").to_ascii_lowercase();
    if host.is_empty() {
        return Err(CoreError::PluginInvalid("bridge has no host".into()));
    }
    let bare_host = host.trim_start_matches('[').trim_end_matches(']');
    let is_loopback = bare_host
        .parse::<IpAddr>()
        .is_ok_and(|ip| ip.is_loopback());
    match url.scheme() {
        "http" if is_loopback => {}
        "https" => {
            if bare_host.parse::<IpAddr>().is_ok() {
                return Err(CoreError::PluginInvalid(
                    "bridge https host is an IP".into(),
                ));
            }
            if !valid_host(&host) {
                return Err(CoreError::PluginInvalid("invalid bridge host".into()));
            }
            // Exact host or subdomain only: substring matching lets a relay
            // domain survive as a label of an unrelated host.
            for known in [
                "allorigins.win",
                "corsproxy.io",
                "cors.eu.org",
                "cors-anywhere.dev",
            ] {
                if host == known || host.ends_with(&format!(".{known}")) {
                    return Err(CoreError::PluginInvalid(
                        "public relay is not a bridge".into(),
                    ));
                }
            }
        }
        _ => {
            return Err(CoreError::PluginInvalid(
                "bridge must be https or local http".into(),
            ))
        }
    }
    Ok(url.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_bridge_is_accepted() {
        assert!(validate_bridge_url("http://127.0.0.1:8787/relay?u=").is_ok());
        assert!(validate_bridge_url("http://[::1]:8787/relay?u=").is_ok());
        assert!(validate_bridge_url("http://[fe80::1]:8787/").is_err());
    }

    #[test]
    fn public_cors_relays_are_rejected() {
        assert!(validate_bridge_url("https://api.allorigins.win/raw?url=").is_err());
        assert!(validate_bridge_url("https://corsproxy.io/?url=").is_err());
        assert!(validate_bridge_url("https://cors.eu.org/").is_err());
        assert!(validate_bridge_url("https://api.allorigins.win.evil.invalid/").is_ok());
        assert!(validate_bridge_url("https://sub.api.allorigins.win/").is_err());
    }

    #[test]
    fn remote_plaintext_and_credentials_are_rejected() {
        assert!(validate_bridge_url("http://relay.example.invalid/").is_err());
        assert!(validate_bridge_url("https://user:pw@relay.example.invalid/").is_err());
        assert!(validate_bridge_url("https://relay.example.invalid/").is_ok());
    }
}
