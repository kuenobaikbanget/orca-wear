#!/usr/bin/env bash
set -euo pipefail

PACKAGE_ID="dev.kueno.orcawear"
REMOTE_FILES_DIR="/sdcard/Android/data/${PACKAGE_ID}/files"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

ADB_BIN="${ADB:-adb}"
ADB_ARGS=()
if [[ -n "${ADB_SERIAL:-}" ]]; then
  ADB_ARGS+=(-s "${ADB_SERIAL}")
fi

CONFIG_FILE="${1:-${PROJECT_DIR}/bots.local.json}"
AVATARS_DIR="${2:-${PROJECT_DIR}/avatars}"

if ! command -v "${ADB_BIN}" >/dev/null 2>&1; then
  echo "Error: adb not found in PATH. Set ADB=/path/to/adb or install platform-tools." >&2
  exit 1
fi

echo "Checking ADB device connection..."
"${ADB_BIN}" "${ADB_ARGS[@]}" get-state >/dev/null

echo "Ensuring remote directories exist on watch..."
"${ADB_BIN}" "${ADB_ARGS[@]}" shell "mkdir -p '${REMOTE_FILES_DIR}/avatars'"

pushed_any=0

if [[ -f "${CONFIG_FILE}" ]]; then
  if command -v python3 >/dev/null 2>&1; then
    if ! python3 -m json.tool "${CONFIG_FILE}" >/dev/null 2>&1; then
      echo "Error: ${CONFIG_FILE} is NOT valid JSON — refusing to push a broken config." >&2
      echo "Fix it first, e.g.: python3 -m json.tool ${CONFIG_FILE}" >&2
      exit 1
    fi
    echo "Config JSON syntax OK."
  elif command -v jq >/dev/null 2>&1; then
    if ! jq empty "${CONFIG_FILE}" >/dev/null 2>&1; then
      echo "Error: ${CONFIG_FILE} is NOT valid JSON — refusing to push a broken config." >&2
      echo "Fix it first, e.g.: jq empty ${CONFIG_FILE}" >&2
      exit 1
    fi
    echo "Config JSON syntax OK."
  else
    echo "Warning: neither python3 nor jq found — skipping JSON validation for ${CONFIG_FILE}." >&2
  fi
  echo "Pushing config: ${CONFIG_FILE} -> ${REMOTE_FILES_DIR}/bots.local.json"
  "${ADB_BIN}" "${ADB_ARGS[@]}" push "${CONFIG_FILE}" "${REMOTE_FILES_DIR}/bots.local.json"
  pushed_any=1
else
  echo "Skipping config: ${CONFIG_FILE} not found (copy bots.example.json to bots.local.json first)."
fi

if [[ -d "${AVATARS_DIR}" ]]; then
  shopt -s nullglob
  png_files=("${AVATARS_DIR}"/*.png)
  shopt -u nullglob
  if [[ ${#png_files[@]} -gt 0 ]]; then
    for avatar in "${png_files[@]}"; do
      filename="$(basename "${avatar}")"
      echo "Pushing avatar: ${avatar} -> ${REMOTE_FILES_DIR}/avatars/${filename}"
      "${ADB_BIN}" "${ADB_ARGS[@]}" push "${avatar}" "${REMOTE_FILES_DIR}/avatars/${filename}"
      pushed_any=1
    done
  else
    echo "No *.png files found in ${AVATARS_DIR}."
  fi
else
  echo "No avatars directory at ${AVATARS_DIR} (optional)."
fi

if [[ ${pushed_any} -eq 0 ]]; then
  echo "Nothing was pushed. Create bots.local.json and/or avatars/<botId>.png and re-run."
  exit 1
fi

echo "Done! Reopen or resume Orca on your watch to apply the updated config and avatars."
