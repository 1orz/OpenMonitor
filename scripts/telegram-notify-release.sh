#!/usr/bin/env bash
#
# Notify Telegram about a new release.
#
# Posts the release notes as a standalone text message in the APK topic
# (message_thread_id=7) of the supergroup, then uploads the 3 APKs
# (arm64-v8a, armeabi-v7a, universal) as a single media group below it so the
# notes appear above the files. Pins the notes message, then broadcasts an
# announcement linking back to it in the main channel.
#
# Required env:
#   TELEGRAM_BOT_TOKEN   bot token
#   TELEGRAM_CHAT_ID     supergroup id (e.g. -1003901540451)
#   TELEGRAM_THREAD_ID   topic id for APK drops (e.g. 7)
#   TELEGRAM_CHAT_USER   supergroup username for public message link (e.g. OpenMonitor)
#   VERSION_NAME         e.g. 1.2.3 or 1.2.3-beta.1 or 1.2.3-alpha.2
#   VERSION_CODE         integer
#   TAG                  git tag, e.g. v1.2.3
#   CHANNEL              stable | beta | alpha
#   APK_DIR              directory containing renamed APKs
#   GITHUB_REPOSITORY    owner/repo (auto-provided by Actions)

set -euo pipefail

: "${TELEGRAM_BOT_TOKEN:?}"
: "${TELEGRAM_CHAT_ID:?}"
: "${TELEGRAM_THREAD_ID:?}"
: "${TELEGRAM_CHAT_USER:?}"
: "${VERSION_NAME:?}"
: "${VERSION_CODE:?}"
: "${TAG:?}"
: "${CHANNEL:?}"
: "${APK_DIR:?}"
: "${GITHUB_REPOSITORY:?}"

API="https://api.telegram.org/bot${TELEGRAM_BOT_TOKEN}"

case "$CHANNEL" in
  stable) EMOJI="🚀"; LABEL="Stable Release" ;;
  beta)   EMOJI="🧪"; LABEL="Beta Release" ;;
  alpha)  EMOJI="⚗️"; LABEL="Alpha Release" ;;
  *)      EMOJI="📦"; LABEL="Release" ;;
esac

RELEASE_URL="https://github.com/${GITHUB_REPOSITORY}/releases/tag/${TAG}"

# Resolve the APK files. Missing ones are skipped with a warning.
resolve_apk () {
  local abi="$1"
  local file
  file=$(ls "${APK_DIR}"/*"${abi}"*.apk 2>/dev/null | head -1 || true)
  if [[ -z "$file" ]]; then
    echo "  WARN: no APK found for ABI=${abi} in ${APK_DIR}" >&2
    return 0
  fi
  printf '%s' "$file"
}

APK_ARM64=$(resolve_apk "arm64-v8a")
APK_ARM32=$(resolve_apk "armeabi-v7a")
APK_UNIV=$(resolve_apk "universal")

if [[ -z "$APK_ARM64" && -z "$APK_ARM32" && -z "$APK_UNIV" ]]; then
  echo "ERROR: no APKs found in ${APK_DIR}" >&2
  ls -la "${APK_DIR}" >&2 || true
  exit 1
fi

# Release notes text message, posted first so it renders above the APKs.
NOTES_TEXT=$(cat <<EOF
${EMOJI} <b>OpenMonitor ${TAG}</b>
Channel: <code>${CHANNEL}</code>
versionName: <code>${VERSION_NAME}</code>
versionCode: <code>${VERSION_CODE}</code>

Release notes: ${RELEASE_URL}
EOF
)

echo "→ Posting release notes to thread ${TELEGRAM_THREAD_ID}..."
NOTES_RESP=$(curl -sSf -X POST "${API}/sendMessage" \
  --data-urlencode "chat_id=${TELEGRAM_CHAT_ID}" \
  --data-urlencode "message_thread_id=${TELEGRAM_THREAD_ID}" \
  --data-urlencode "text=${NOTES_TEXT}" \
  --data-urlencode "parse_mode=HTML" \
  --data-urlencode "disable_web_page_preview=true" \
  --data-urlencode "disable_notification=false")

HEAD_MSG_ID=$(
  printf '%s' "$NOTES_RESP" | python3 -c \
    'import sys, json; print(json.load(sys.stdin)["result"]["message_id"])'
)
if [[ -z "$HEAD_MSG_ID" ]]; then
  echo "ERROR: could not parse message_id from sendMessage response:" >&2
  echo "$NOTES_RESP" >&2
  exit 1
fi
echo "  notes message_id = ${HEAD_MSG_ID}"

# Build the media[] JSON array and the -F file attachments in the same order.
# Python keeps the JSON correct (escaping, ordering) while bash assembles curl args.
MEDIA_JSON=$(
  APK_ARM64="$APK_ARM64" APK_ARM32="$APK_ARM32" APK_UNIV="$APK_UNIV" \
  TAG="$TAG" \
  python3 - <<'PY'
import json, os
items = [
    ("arm64-v8a",    os.environ["APK_ARM64"]),
    ("armeabi-v7a",  os.environ["APK_ARM32"]),
    ("universal",    os.environ["APK_UNIV"]),
]
tag = os.environ["TAG"]

media = []
for idx, (abi, path) in enumerate(items):
    if not path:
        continue
    attach_key = f"apk{idx}"
    media.append({
        "type": "document",
        "media": f"attach://{attach_key}",
        "caption": f"📎 <b>{abi}</b> — {tag}",
        "parse_mode": "HTML",
    })
print(json.dumps(media))
PY
)

FORM_ARGS=(
  -F "chat_id=${TELEGRAM_CHAT_ID}"
  -F "message_thread_id=${TELEGRAM_THREAD_ID}"
  -F "media=${MEDIA_JSON}"
  -F "reply_to_message_id=${HEAD_MSG_ID}"
  -F "disable_notification=true"
)

idx=0
for path in "$APK_ARM64" "$APK_ARM32" "$APK_UNIV"; do
  if [[ -n "$path" ]]; then
    FORM_ARGS+=( -F "apk${idx}=@${path}" )
  fi
  idx=$((idx + 1))
done

echo "→ Uploading media group to thread ${TELEGRAM_THREAD_ID}..."
curl -sSf -X POST "${API}/sendMediaGroup" "${FORM_ARGS[@]}" >/dev/null

# --- Pin the head message. Non-fatal: the bot may not be a group admin. ---
echo "→ Pinning head message..."
if ! curl -sSf -X POST "${API}/pinChatMessage" \
      --data-urlencode "chat_id=${TELEGRAM_CHAT_ID}" \
      --data-urlencode "message_id=${HEAD_MSG_ID}" \
      --data-urlencode "disable_notification=false" >/dev/null; then
  echo "  WARN: pinChatMessage failed (bot may lack admin rights); continuing" >&2
fi

# --- Broadcast announcement in the main channel with deep link to head. ---
HEAD_LINK="https://t.me/${TELEGRAM_CHAT_USER}/${TELEGRAM_THREAD_ID}/${HEAD_MSG_ID}"
BROADCAST=$(cat <<EOF
📣 <b>OpenMonitor ${TAG}</b> ${LABEL}

前往下载 / Get it here:
${HEAD_LINK}
EOF
)

echo "→ Broadcasting to main channel..."
curl -sSf -X POST "${API}/sendMessage" \
  --data-urlencode "chat_id=${TELEGRAM_CHAT_ID}" \
  --data-urlencode "text=${BROADCAST}" \
  --data-urlencode "parse_mode=HTML" \
  --data-urlencode "disable_web_page_preview=true" \
  --data-urlencode "disable_notification=false" >/dev/null

echo "Done."
