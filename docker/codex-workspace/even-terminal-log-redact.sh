#!/usr/bin/env bash
# BOXP-1014: hide the Even Terminal connection token before the output of
# even-terminal reaches the container log (and from there the shared Loki).
#
# even-terminal 0.10.x prints, at every start, "Full token: <token>", a
# shortened "Token: xxxxxxxx...yyyy", the connection URL "...?token=<token>&..."
# and a QR code of that URL. This filter reads stdin line by line and writes:
#   - ANSI colour sequences removed (so the rules below see plain text)
#   - a line made only of QR block characters (▀ ▄ █ and spaces) ->
#     "<even-terminal QR code redacted>"
#   - "<...token> : rest of line" (any case) -> "<...token>: <redacted>"
#   - "token=<value>" (any case, value up to & / space / quote) ->
#     "token=<redacted>"
#   - "Bearer <value>" -> "Bearer <redacted>"
# Everything else passes unchanged. The rules do not depend on the token
# value, so a token that is not known here is hidden as well.
set -euo pipefail

esc=$'\033'
block='\(▀\|▄\|█\)'
exec env LC_ALL=C sed -u \
  -e "s/${esc}\[[0-9;]*[A-Za-z]//g" \
  -e "s/^[[:space:]]*${block}\(${block}\|[[:space:]]\)*\$/<even-terminal QR code redacted>/" \
  -e 's/\([Tt][Oo][Kk][Ee][Nn]\)[[:space:]]*:.*/\1: <redacted>/' \
  -e "s/\([Tt][Oo][Kk][Ee][Nn]=\)[^&[:space:]\"'<>]*/\1<redacted>/g" \
  -e "s/\([Bb][Ee][Aa][Rr][Ee][Rr][[:space:]][[:space:]]*\)[^[:space:]\"'<>]*/\1<redacted>/g"
