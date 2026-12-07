"""Stage 0 check: the driver's pilot hook in dry mode against a snapshot run (docs/llm-pilot-plan.md).

Replays every game of the given snapshot runs with decide= on both seats and dry=1 (every decision
recorded, none answered, nothing stopped) and checks, game by game:

1. the result record is the baseline's (the hook changes nothing in how the game plays);
2. the snapshot file is the baseline's, byte for byte;
3. the driver's close flag agrees with the probe's ``close_spot`` (tools/probe/make_cases.py) on
   every decision of the pilot's kinds, with close_spot's mulligan clause that reads Forge's own
   choice left out (the driver decides before Forge's choice is known).

Usage: python3 tools/llm_pilot/crosscheck.py runs/probe-b3/* --out runs/pilot-crosscheck
"""

import argparse
import collections
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tools" / "probe"))

from tools.llm_pilot.payload import KINDS, decision_key  # noqa: E402


def python_close(d, cards):
    from make_cases import close_spot
    if d["kind"] == "mulligan":
        lands = sum(cards.is_land(c) for c in d["state"]["you"]["hand"])
        return lands in (2, 5) or d["context"]["mulligansSoFar"] > 0
    if "unresolved" in d["forge"]:
        # close_spot skips decisions Forge never resolved; the driver cannot know that in advance
        d = dict(d, forge={})
    return close_spot(d, cards)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("runs", nargs="+")
    ap.add_argument("--out", required=True)
    ap.add_argument("--workers", type=int, default=None)
    args = ap.parse_args(argv)
    from make_cases import Cards
    from mtgsim.forge import find_install
    from mtgsim.runner import Job, run_jobs
    out = Path(args.out).resolve()
    (out / "snapshots").mkdir(parents=True, exist_ok=True)
    jobs, base = {}, {}
    for r in args.runs:
        run = Path(r).resolve()
        if not (run / "games.jsonl").is_file():
            continue
        for line in open(run / "games.jsonl"):
            rec = json.loads(line)
            a, b, i = rec["id"].split("|")[:3]
            name = "%s__%s__%04d.jsonl" % (a, b, int(i))
            job = Job(id=rec["id"], seed=rec["seed"], decks=[str(run / "decks" / (s + ".dck")) for s in rec["seats"]],
                      snap_path=str(out / "snapshots" / (run.name + "__" + name)),
                      decide="0,1:" + ",".join(KINDS), dry=True, meta={"run": str(run), "snap": name})
            jobs.setdefault(str(run), []).append(job)
            base[(str(run), rec["id"])] = rec
    results = {}

    def on_result(job, result):
        results[(job.meta["run"], job.id)] = (job, result)

    for run, js in jobs.items():
        run_jobs(find_install(), js, on_result, workers=args.workers, log_dir=out / "logs",
                 profile_dir=Path(run) / "ai")
    cards = Cards()
    same_result = same_snap = 0
    agree = collections.Counter()
    disagree = []
    per_game_close = []
    for (run, gid), (job, res) in sorted(results.items()):
        rec = base[(run, gid)]
        if (res.get("status"), res.get("winner"), res.get("turns"), res.get("players")) == \
                (rec["status"], rec["winner_seat"], rec["turns"], rec["players"]):
            same_result += 1
        old = Path(run) / "snapshots" / job.meta["snap"]
        new = Path(job.snap_path)
        if old.is_file() and new.is_file() and old.read_bytes() == new.read_bytes():
            same_snap += 1
        lines = [json.loads(l) for l in open(old)][1:] if old.is_file() else []
        by_key = {decision_key(d): d for d in lines}
        close = 0
        for e in (res.get("pilot") or {}).get("decisions", []):
            close += e["close"]
            d = by_key.get(e["key"])
            if d is None:
                disagree.append((gid, e["key"], e["kind"], "not in the baseline snapshots"))
                continue
            py = python_close(d, cards)
            if py == e["close"]:
                agree[e["kind"]] += 1
            else:
                disagree.append((gid, e["key"], e["kind"], "driver %s, close_spot %s" % (e["close"], py)))
        per_game_close.append(close)
    n = len(results)
    print("%d games: result identical %d, snapshots identical %d" % (n, same_result, same_snap))
    print("close flag agrees on %d decisions %s; disagrees on %d" % (sum(agree.values()), dict(agree), len(disagree)))
    for d in disagree[:20]:
        print("  ", *d)
    if per_game_close:
        per_game_close.sort()
        print("close decisions per game (both seats): mean %.1f, median %d, 90th percentile %d"
              % (sum(per_game_close) / n, per_game_close[n // 2], per_game_close[int(n * 0.9)]))
    (out / "summary.json").write_text(json.dumps({
        "games": n, "result_identical": same_result, "snapshots_identical": same_snap,
        "agree": dict(agree), "disagree": disagree}, indent=1) + "\n")
    return 0 if same_result == n and same_snap == n and not disagree else 1


if __name__ == "__main__":
    sys.exit(main())
