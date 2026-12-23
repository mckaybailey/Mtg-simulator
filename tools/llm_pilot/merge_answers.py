"""merge_answers.py ROUNDDIR BATCH: join the answers of several attempts at one batch.

Subagents sometimes drop a case. Move the short file to batch-KK.answers.bad1.json, ask the batch
again, then run this: for each case the earliest attempt that answered it wins, so asking again
never replaces an answer. Remove an invalid answer from the badN file by hand first.
"""
import glob
import json
import os
import re
import sys

folder, batch = sys.argv[1], sys.argv[2]
with open(f"{folder}/batch-{batch}.txt", encoding="utf-8") as fh:
    order = re.findall(r"=== CASE (\S+) ===", fh.read())
current = f"{folder}/batch-{batch}.answers.json"
files = sorted(glob.glob(f"{folder}/batch-{batch}.answers.bad*.json"))
if os.path.exists(current):
    files.append(current)
answers = {}
for name in files:
    try:
        with open(name, encoding="utf-8") as fh:
            rows = json.load(fh)
    except ValueError:
        continue
    for row in rows:
        if isinstance(row, dict) and "case" in row:
            answers.setdefault(row["case"], row)
missing = [c for c in order if c not in answers]
if missing:
    sys.exit(f"still missing {missing}")
if os.path.exists(current):
    os.rename(current, f"{folder}/batch-{batch}.answers.bad{len(files)}.json")
with open(current, "w", encoding="utf-8") as fh:
    json.dump([answers[c] for c in order], fh, indent=1)
print("merged", batch, len(order))
