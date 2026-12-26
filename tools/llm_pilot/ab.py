"""The A/B of a pilot stage: the same games with Claude's decisions and with Forge on both seats.

  ab.py forge RUN             play RUN's games with Forge's AI alone, into RUN/forge.jsonl (one short row a game)
  ab.py report RUN DECK       DECK's win rate per pairing in both arms, and the paired difference

``forge`` checks its results against decks/standard/meta/sim-matchups.json, the stored calibration run, when the
games are that run's games: the per-pairing records must be equal, which shows the arm is the same as the baseline.
"""
import argparse
import collections
import json
import math
import random
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tools" / "llm_pilot"))
import pilot  # noqa: E402

STORED = ROOT / "decks" / "standard" / "meta" / "sim-matchups.json"


def forge_arm(args):
    from mtgsim.experiment import _record
    from mtgsim.forge import find_install
    from mtgsim.runner import Job, run_jobs
    run = Path(args.run).resolve()
    out = run / "forge.jsonl"
    config = pilot.load_config(run)
    done = {r["id"] for r in pilot.read_jsonl(out)} if out.exists() else set()
    jobs = [Job(id=g["id"], seed=g["seed"], decks=[str(run / "decks" / (k + ".dck")) for k in g["seats"]],
                timeout=config.get("timeout", 180), meta={k: g[k] for k in ("a", "b", "game", "seats")})
            for g in config["games"] if g["id"] not in done]
    fields = ("id", "a", "b", "game", "seats", "seed", "status", "winner_seat", "first_seat", "turns", "end_reason")

    def on_result(job, result):
        record = _record(job, result)
        pilot.append_jsonl(out, [{f: record[f] for f in fields}])

    if jobs:
        run_jobs(find_install(), jobs, on_result, workers=args.workers, log_dir=run / "logs", profile_dir=run / "ai")
    rows = pilot.read_jsonl(out)
    print("%d games: %s" % (len(rows), dict(collections.Counter(r["status"] for r in rows))))
    check_stored(rows)


def winner(row):
    w = row.get("winner_seat")
    return row["seats"][w] if w is not None and w >= 0 else None


def check_stored(rows):
    stored = {(m["a"], m["b"]): m for m in json.loads(STORED.read_text())["pairings"]}
    pairs = collections.defaultdict(lambda: [0, 0])
    for r in rows:
        w = winner(r)
        if w:
            pairs[r["a"], r["b"]][0] += w == r["a"]
            pairs[r["a"], r["b"]][1] += 1
    bad = [(k, v, stored.get(k)) for k, v in sorted(pairs.items())
           if k not in stored or [stored[k]["wins"], stored[k]["decided"]] != v]
    print("pairings equal to the stored calibration run: %d of %d" % (len(pairs) - len(bad), len(pairs)))
    for b in bad:
        print("  differs:", b)


def wilson(w, n, z=1.96):
    if not n:
        return (0.0, 1.0)
    p, d = w / n, 1 + z * z / n
    c, h = p + z * z / (2 * n), z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n))
    return ((c - h) / d, (c + h) / d)


def paired(pairs, reps=10000, seed=1):
    """(difference in points, low, high) of the second arm minus the first, bootstrapped over games in each pairing."""
    rng = random.Random(seed)
    strata = collections.defaultdict(list)
    for opp, f, c in pairs:
        strata[opp].append(c - f)
    n = len(pairs)
    draws = sorted(sum(sum(rng.choices(v, k=len(v))) for v in strata.values()) / n for _ in range(reps))
    return (100 * sum(c - f for _, f, c in pairs) / n, 100 * draws[int(.025 * reps)], 100 * draws[int(.975 * reps)])


def report(args):
    run = Path(args.run)
    forge = {r["id"]: r for r in pilot.read_jsonl(run / "forge.jsonl")}
    claude = pilot.finished(run)
    pairs, skipped = [], 0
    for gid, c in sorted(claude.items()):
        f = forge[gid]
        if not winner(c) or not winner(f):
            skipped += 1
            continue
        opp = c["b"] if c["a"] == args.deck else c["a"]
        pairs.append((opp, int(winner(f) == args.deck), int(winner(c) == args.deck)))
    n = len(pairs)
    print("%d paired games decided in both arms (%d left out)" % (n, skipped))
    print("%-22s %4s %7s %7s %7s" % ("opponent", "n", "Forge", "Claude", "diff"))
    for opp in sorted({p[0] for p in pairs}):
        v = [p for p in pairs if p[0] == opp]
        f, c = sum(p[1] for p in v), sum(p[2] for p in v)
        print("%-22s %4d %3d %3.0f%% %3d %3.0f%% %+6.1f" % (opp, len(v), f, 100 * f / len(v), c, 100 * c / len(v),
                                                          100 * (c - f) / len(v)))
    for name, i in (("Forge", 1), ("Claude", 2)):
        w = sum(p[i] for p in pairs)
        print("%-7s %d of %d, %.1f%% (%.1f-%.1f)" % ((name, w, n, 100 * w / n) + tuple(100 * x for x in wilson(w, n))))
    d = paired(pairs)
    print("difference %+.1f points (paired, %+.1f to %+.1f)" % d)
    flips = collections.Counter((p[1], p[2]) for p in pairs)
    print("won only with Claude %d, only with Forge %d, same result %d" % (flips[0, 1], flips[1, 0],
                                                                          flips[0, 0] + flips[1, 1]))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("forge")
    p.add_argument("run")
    p.add_argument("-j", "--workers", type=int, default=None)
    p = sub.add_parser("report")
    p.add_argument("run")
    p.add_argument("deck")
    args = ap.parse_args(argv)
    {"forge": forge_arm, "report": report}[args.cmd](args)


if __name__ == "__main__":
    main()
