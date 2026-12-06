#!/usr/bin/env bash
# BOXP-1071: /usr/local/bin/even-terminal in the image. Every invocation uses
# ~/.even-terminal/config.v2.json unless the caller names a --config itself.
# Spec: vault Projects/codex-workspace-even-terminal-config/spec.md
#
# even-terminal 0.20 defaults to ~/.even-terminal/config.json and migrates a
# version 1 file there in place (and writes config.json.v1.bak and a token
# file next to it). That file has to stay version 1 so that a revert to
# 0.10.5, which refuses version 2, still starts. The server start passes
# --config itself; this wrapper covers the commands an operator types, such as
# `even-terminal config` or `even-terminal config port 3456`.
#
# --config is a global option in 0.20 (start and config read it with
# optsWithGlobals). A caller's own --config does not override a global one
# put in front of it, so nothing is added when the caller gives one.
# `_claude-hook` is dispatched before option parsing and is passed as is.
set -euo pipefail

real="${EVEN_TERMINAL_REAL:-/usr/local/lib/node_modules/@evenrealities/even-terminal/dist/main.js}"

if [[ "${1:-}" == "_claude-hook" || -z "${HOME:-}" ]]; then
  exec "${real}" "$@"
fi
for arg in "$@"; do
  if [[ "${arg}" == "--config" || "${arg}" == --config=* ]]; then
    exec "${real}" "$@"
  fi
done
exec "${real}" --config "${HOME}/.even-terminal/config.v2.json" "$@"
