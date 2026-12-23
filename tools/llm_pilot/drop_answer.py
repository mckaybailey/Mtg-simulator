"""drop_answer.py ROUNDDIR BATCH CASE...: prepare a batch whose answers were rejected to be asked again.

Moves batch-KK.answers.json to the next free batch-KK.answers.badN.json without the invalid CASEs, so
merge_answers.py keeps every valid answer already given and takes only the dropped cases from the
new attempt. Give no CASE when the attempt only left some out.
"""
import json
import os
import sys

folder, batch, drop = sys.argv[1], sys.argv[2], set(sys.argv[3:])
current = f"{folder}/batch-{batch}.answers.json"
n = 1
while os.path.exists(f"{folder}/batch-{batch}.answers.bad{n}.json"):
    n += 1
with open(current, encoding="utf-8") as fh:
    rows = json.load(fh)
kept = [r for r in rows if r.get("case") not in drop]
with open(f"{folder}/batch-{batch}.answers.bad{n}.json", "w", encoding="utf-8") as fh:
    json.dump(kept, fh, indent=1)
os.remove(current)
print(f"batch {batch}: kept {len(kept)} of {len(rows)} answers")
