#!/bin/bash
# step.sh RUN RRR MODEL: wait for every answer file of round RRR, collect, commit and push, then
# replay the games and write the next round. Exit 1: answers missing after 9 minutes; 2: a batch
# must be asked again (merge_answers.py); 3: the push failed.
cd "$(dirname "$0")/../.." || exit 1
run=$1; rrr=$2; model=$3; d=$run/rounds/$rrr
want=$(ls "$d"/batch-??.txt | wc -l)
have() { ls "$d"/batch-??.answers.json 2>/dev/null | wc -l; }
for _ in $(seq 180); do [ "$(have)" -ge "$want" ] && break; sleep 3; done
if [ "$(have)" -lt "$want" ]; then
  echo "TIMEOUT $(have)/$want; missing:"
  for f in "$d"/batch-??.txt; do [ -e "${f%.txt}.answers.json" ] || basename "$f" .txt; done
  exit 1
fi
out=$(python3 tools/llm_pilot/pilot.py collect "$run" --model "$model" 2>&1); echo "$out"
echo "$(date -u +%FT%TZ) round $rrr collected" >> "$run/timing.log"
git add "$run"
git commit -qm "$(basename "$run"): round $rrr

Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>
Claude-Session: https://claude.ai/code/session_018QGFjZT4zp4eE1WvosRomE"
git push -q -u origin HEAD || { echo "PUSH FAILED"; exit 3; }
if grep -q "ask again" <<<"$out"; then echo "ASK AGAIN present"; exit 2; fi
python3 tools/llm_pilot/pilot.py round "$run" --workers 4
echo "$(date -u +%FT%TZ) next round written" >> "$run/timing.log"
