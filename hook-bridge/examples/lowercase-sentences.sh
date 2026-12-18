#!/bin/sh
# Lowercase the first ASCII letter of every sentence (stdin -> stdout).
# Preserves multi-line input cleanly without adding trailing newlines.
exec awk '{
    if (NR > 1) printf "\n"
    out = ""
    n = length($0)
    sentence_start = 1
    for (i = 1; i <= n; i++) {
        c = substr($0, i, 1)
        if (sentence_start && c ~ /[A-Za-z]/) {
            out = out tolower(c)
            sentence_start = 0
        } else {
            out = out c
        }
        if (c ~ /[.!?]/ && substr($0, i + 1, 1) == " ") {
            sentence_start = 1
        }
    }
    printf "%s", out
}'
