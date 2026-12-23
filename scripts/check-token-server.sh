#!/usr/bin/env bash
# Checks that the LiveKit Cloud Development Token Server returns credentials
# for the configured token server ID, room, and server URL.
set -euo pipefail

TOKEN_SERVER_ID="${TOKEN_SERVER_ID:-nexusavatartest-2i545b}"
ROOM_NAME="${ROOM_NAME:-nexus-camera-test}"
PARTICIPANT_NAME="${PARTICIPANT_NAME:-camera-test-device}"
EXPECTED_SERVER_URL="${EXPECTED_SERVER_URL:-wss://nexus-avatar-test-fnwytt24.livekit.cloud}"
ENDPOINT="https://cloud-api.livekit.io/api/v2/sandbox/connection-details"

body_file="$(mktemp)"
trap 'rm -f "$body_file"' EXIT

http_code="$(curl -sS -m 20 -o "$body_file" -w "%{http_code}" \
  -X POST "$ENDPOINT" \
  -H "Content-Type: application/json" \
  -H "X-Sandbox-ID: $TOKEN_SERVER_ID" \
  -d "{\"room_name\":\"$ROOM_NAME\",\"participant_name\":\"$PARTICIPANT_NAME\",\"participant_identity\":\"$PARTICIPANT_NAME\"}")"

echo "Token server HTTP status: $http_code"
if [ "$http_code" != "200" ]; then
  echo "FAIL: token server did not return 200."
  sed 's/"participant_token":"[^"]*"/"participant_token":"<redacted>"/' "$body_file"
  echo
  exit 1
fi

body="$(cat "$body_file")"
redacted="$(printf '%s' "$body" | sed 's/"participant_token":"[^"]*"/"participant_token":"<redacted>"/')"
echo "Response: $redacted"

ok=1
case "$body" in
  *"\"server_url\":\"$EXPECTED_SERVER_URL\""*) echo "OK: server_url matches $EXPECTED_SERVER_URL" ;;
  *) echo "FAIL: server_url does not match $EXPECTED_SERVER_URL"; ok=0 ;;
esac
case "$body" in
  *"\"room_name\":\"$ROOM_NAME\""*) echo "OK: room_name matches $ROOM_NAME" ;;
  *) echo "FAIL: room_name does not match $ROOM_NAME"; ok=0 ;;
esac
case "$body" in
  *'"participant_token":'*) echo "OK: participant_token is present" ;;
  *) echo "FAIL: participant_token is missing"; ok=0 ;;
esac

if [ "$ok" != "1" ]; then
  exit 1
fi
echo "PASS: Development Token Server is configured correctly."
