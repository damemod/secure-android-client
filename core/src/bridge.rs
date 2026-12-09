//! Optional relay. The default path is direct https from the app. A relay is
//! only used when the user explicitly supplies a URL; transport and credential
//! rules still apply. A relay sees every requested URL, so the trust decision
//! is left to the user.

use crate::error::{CoreError, Result};
use crate::sanitize::valid_host;
use std::net::IpAddr;
use url::Url;

/// Explicit relay transport policy. `true` is the default HTTPS-only floor;
/// `false` is an explicit opt-in that additionally allows numeric HTTP
/// loopback. It never allows plaintext external hosts.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct BridgePolicy {
    pub https_only: bool,
}

impl BridgePolicy {
    /// Conservative default: HTTPS hosts only.
    pub const HTTPS_ONLY: Self = Self { https_only: true };
    /// Explicit local relay opt-in: HTTPS hosts plus numeric HTTP loopback.
    pub const LOCAL_HTTP_RELAY: Self = Self { https_only: false };
}

// Keep the legacy `https_only: bool` call sites (JNI settings and relay
// dispatch) working while giving crate-external Rust callers a typed policy.
impl From<bool> for BridgePolicy {
    fn from(https_only: bool) -> Self {
        Self { https_only }
    }
}

/// Validate a relay base URL using the default HTTPS-only policy.
/// The explicit opt-out policy additionally accepts numeric HTTP loopback;
/// plaintext external hosts, HTTPS IP literals and userinfo remain blocked.
pub fn validate_bridge_url(raw: &str) -> Result<String> {
    validate_bridge_url_with_policy(raw, BridgePolicy::HTTPS_ONLY)
}

/// Explicit validation entry for Rust callers that deliberately opt into a
/// local HTTP relay. The default `validate_bridge_url` remains HTTPS-only.
pub fn validate_bridge_url_with_policy(
    raw: &str,
    policy: impl Into<BridgePolicy>,
) -> Result<String> {
    let policy = policy.into();
    Ok(parse_bridge_url(raw, policy.https_only)?.to_string())
}

/// Same validation at settings entry and immediately before relay dispatch.
pub(crate) fn validate_bridge_policy(raw: &str, https_only: bool) -> Result<String> {
    validate_bridge_url_with_policy(raw, BridgePolicy { https_only })
}

fn parse_bridge_url(raw: &str, https_only: bool) -> Result<Url> {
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
    let is_loopback = bare_host.parse::<IpAddr>().is_ok_and(|ip| ip.is_loopback());
    match url.scheme() {
        "http" if is_loopback && https_only => return Err(CoreError::RelayHttpsRequired),
        "http" if is_loopback => {}
        "http" => {
            return Err(CoreError::PluginInvalid(
                "HTTP relay must use loopback".into(),
            ));
        }
        "https" => {
            if bare_host.parse::<IpAddr>().is_ok() {
                return Err(CoreError::PluginInvalid(
                    "bridge https host is an IP".into(),
                ));
            }
            if !valid_host(&host) {
                return Err(CoreError::PluginInvalid("invalid bridge host".into()));
            }
            // A relay is user-chosen infrastructure. Transport and credential
            // floors above are the hard safety rules; which third party to
            // trust with request visibility is the user's decision, so no
            // host blocklist is enforced here.
        }
        _ => {
            return Err(CoreError::PluginInvalid(
                "bridge must be https or local http".into(),
            ))
        }
    }
    Ok(url)
}

/// Attach a target URL as a percent-encoded `url` query parameter to a
/// validated relay base. The relay is a transport only: callers must validate
/// the target against the host allowlist independently before using this.
///
/// Query edits go through the parsed `Url` so a fragment (`#...`) is never
/// mistaken for query text: with a base such as `.../fetch?url=#tab`,
/// `#tab` is a fragment and a later `format=json` after it is not a query
/// parameter to preserve. String-level splitting would fold that fragment
/// into the outgoing query and change its meaning.
pub fn build_relay_url(base: &str, target: &str) -> Result<String> {
    build_relay_url_with_policy(base, target, BridgePolicy::HTTPS_ONLY)
}

pub fn build_relay_url_with_policy(
    base: &str,
    target: &str,
    policy: impl Into<BridgePolicy>,
) -> Result<String> {
    let policy = policy.into();
    let mut url = parse_bridge_url(base, policy.https_only)?;
    let existing: Vec<(String, String)> = url.query_pairs().into_owned().collect();
    let mut replaced = false;
    {
        let mut query = url.query_pairs_mut();
        query.clear();
        for (key, value) in existing {
            if key == "url" {
                // A preset often ends in `?url=` with an empty value. Replace
                // that parameter in place and drop duplicates. Appending a
                // second `url=` makes upstream proxies fetch nothing.
                if !replaced {
                    query.append_pair("url", target);
                    replaced = true;
                }
            } else {
                query.append_pair(&key, &value);
            }
        }
        if !replaced {
            query.append_pair("url", target);
        }
    }
    Ok(url.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_bridge_is_accepted() {
        for local in [
            "http://127.0.0.1:8787/relay?u=",
            "http://[::1]:8787/relay?u=",
        ] {
            assert!(matches!(
                validate_bridge_url(local),
                Err(CoreError::RelayHttpsRequired)
            ));
            assert!(validate_bridge_policy(local, false).is_ok());
        }
        assert!(validate_bridge_policy("http://relay.example.invalid/", false).is_err());
        assert!(validate_bridge_url("http://[fe80::1]:8787/").is_err());
    }

    #[test]
    fn public_relays_are_user_choice() {
        // Third-party relays are accepted: the user decides which endpoint
        // to trust with request visibility. Transport/credential rules still
        // apply regardless of host.
        assert!(validate_bridge_url("https://api.allorigins.win/raw?url=").is_ok());
        assert!(validate_bridge_url("https://corsproxy.io/?url=").is_ok());
        assert!(validate_bridge_url("https://cors.eu.org/").is_ok());
        assert!(validate_bridge_url("https://sub.api.allorigins.win/").is_ok());
        // Non-https and credentials remain rejected for every host.
        assert!(validate_bridge_url("http://relay.example.invalid/").is_err());
        assert!(validate_bridge_url("https://user:pw@relay.example.invalid/").is_err());
    }

    #[test]
    fn remote_plaintext_and_credentials_are_rejected() {
        assert!(validate_bridge_url("http://relay.example.invalid/").is_err());
        assert!(validate_bridge_url("https://user:pw@relay.example.invalid/").is_err());
        assert!(validate_bridge_url("https://relay.example.invalid/").is_ok());
    }

    #[test]
    fn relay_base_with_existing_url_param_is_replaced_not_appended() {
        // A preset relay base already ends in `?url=`. The target must replace
        // that parameter, not produce a second `url=` that upstream ignores.
        let built = build_relay_url(
            "https://api.allorigins.win/raw?url=",
            "https://example.invalid/watch?v=a",
        )
        .unwrap();
        let count = built.matches("url=").count();
        assert_eq!(count, 1, "expected one url= param, got {count}: {built}");
        assert!(
            built.contains("url=https%3A%2F%2Fexample.invalid%2Fwatch"),
            "{built}"
        );
    }

    #[test]
    fn relay_url_percent_encodes_target() {
        let base = "https://relay.example.invalid/fetch";
        let built = build_relay_url(base, "https://example.invalid/watch?v=a&x=1").unwrap();
        assert!(built.starts_with("https://relay.example.invalid/fetch?url="));
        assert!(built.contains("https%3A%2F%2Fexample.invalid%2Fwatch"));
        assert!(built.contains("%3Fv%3Da%26x%3D1"));
        // An existing query is preserved with a second parameter.
        let with_query = build_relay_url(
            "https://relay.example.invalid/fetch?k=1",
            "https://x.invalid/",
        )
        .unwrap();
        assert!(with_query.contains("?k=1&url="));
    }

    #[test]
    fn relay_url_keeps_fragment_out_of_query() {
        // A `#` starts a fragment, so everything after it is not query text.
        // String-level splitting would fold `#tab&format=json` into the query
        // and lose the fragment; parsing via Url preserves the boundary.
        let built = build_relay_url(
            "https://relay.example.invalid/fetch?url=#tab&format=json",
            "https://example.invalid/watch",
        )
        .unwrap();
        assert_eq!(built.matches("url=").count(), 1, "{built}");
        assert!(
            built.contains("url=https%3A%2F%2Fexample.invalid%2Fwatch"),
            "{built}"
        );
        assert!(built.contains("#tab&format=json"), "{built}");
        assert!(!built.contains("&format=json#"), "{built}");
    }

    #[test]
    fn explicit_policy_supports_local_relay_without_weakening_defaults() {
        // A crate-external Rust caller can choose the local-relay policy
        // explicitly, while the default remains HTTPS-only.
        assert!(validate_bridge_url_with_policy(
            "http://127.0.0.1:8787/relay?u=",
            BridgePolicy::LOCAL_HTTP_RELAY
        )
        .is_ok());
        let built = build_relay_url_with_policy(
            "http://[::1]:8787/relay?u=",
            "https://example.invalid/watch",
            BridgePolicy::LOCAL_HTTP_RELAY,
        )
        .unwrap();
        assert!(built.starts_with("http://[::1]:8787/relay?u="));
        assert!(built.contains("https%3A%2F%2Fexample.invalid%2Fwatch"));

        // Turning the policy on never opens plaintext external hosts; turning
        // it off keeps the strict default.
        assert!(validate_bridge_url_with_policy(
            "http://relay.example.invalid/",
            BridgePolicy::LOCAL_HTTP_RELAY
        )
        .is_err());
        assert!(matches!(
            validate_bridge_url_with_policy(
                "http://127.0.0.1:8787/relay?u=",
                BridgePolicy::HTTPS_ONLY
            ),
            Err(CoreError::RelayHttpsRequired)
        ));
    }
}
