#!/usr/bin/env bash
# Host-only TLS fixtures, generated on every run. Never used by the app.
set -euo pipefail
cd "$(dirname "$0")/../core"
fixture="$(mktemp -d)"
trap 'rm -rf -- "$fixture"' EXIT
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=RelayTestCA \
  -keyout "$fixture/ca-key.pem" -out "$fixture/ca.pem" 2>"$fixture/ca.log" || {
    cat "$fixture/ca.log" >&2
    exit 1
  }
openssl req -new -newkey rsa:2048 -nodes -subj /CN=relay.invalid \
  -keyout "$fixture/key.pem" -out "$fixture/relay.csr" 2>"$fixture/relay.log" || {
    cat "$fixture/relay.log" >&2
    exit 1
  }
cat > "$fixture/san.cnf" <<'CONFIG'
subjectAltName=DNS:relay.invalid,DNS:origin.invalid
basicConstraints=critical,CA:FALSE
extendedKeyUsage=serverAuth
CONFIG
openssl x509 -req -in "$fixture/relay.csr" -CA "$fixture/ca.pem" -CAkey "$fixture/ca-key.pem" \
  -CAcreateserial -days 1 -extfile "$fixture/san.cnf" -outform DER -out "$fixture/relay.der"
openssl pkcs8 -topk8 -nocrypt -in "$fixture/key.pem" -outform DER -out "$fixture/relay-key.der"
openssl x509 -in "$fixture/ca.pem" -outform DER -out "$fixture/ca.der"
export SECURE_CORE_RELAY_TLS_FIXTURE="$fixture"
for test in transport_matrix_counts_actual_connections auto_terminal_failures_make_no_relay_connections; do
  name="net::relay_tests::$test"
  cargo test --locked --lib "$name" -- --ignored --exact --nocapture >"$fixture/results.log" 2>&1 || {
    cat "$fixture/results.log"
    exit 1
  }
  cat "$fixture/results.log"
  if ! grep -Eq '^test result: ok\. 1 passed; 0 failed; 0 ignored;' "$fixture/results.log"; then
    echo "Relay transport check did not run successfully: $name" >&2
    exit 1
  fi
done
