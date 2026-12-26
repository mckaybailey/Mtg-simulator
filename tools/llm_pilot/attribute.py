"""Which of Claude's decisions changed who won: every game replayed with its first k answers, Forge for the rest.

  attribute.py run RUN OUT [--games N] [-j 4]    writes one row per changed decision to OUT (resumes; engine time only)
  attribute.py report RUN OUT DECK               the wins DECK gained or lost, by seat, decision kind and opponent

With k = 0 a game is the Forge arm's, with all its answers the Claude arm's, so the changes of result between
consecutive k add up to the difference between the arms. A decision whose answer was Forge's own choice changes
nothing: the following decisions come with the same key and hash, and those k are skipped. A row's effect is one
game's change of result (-1, 0 or +1) with Forge playing on for both seats, so only sums over many rows mean something.
"""
import argparse
import collections
import json
import random
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tools" / "llm_pilot"))
import pilot  # noqa: E402
from payload import decision_key  # noqa: E402

LAST = 400  # keys n0..n399 are left to Forge after the first k answers (the longest game uses about 120)


def next_cut(answers, k, entries):
    """The next number of answers worth playing after ``k``, given the run with ``k`` (key -> hash); None at the end."""
    if k >= len(answers):
        return None
    for j in range(k + 1, len(answers)):
        if entries.get(answers[j]["key"]) != answers[j]["hash"]:
            return j
    return len(answers)


def write_cut(path, answers, k):
    rows = {"n%d" % i: {"hash": "*", "payload": "forge"} for i in range(LAST)}
    rows.update({"m%d.%d" % (s, m): {"hash": "*", "payload": "forge"} for s in (0, 1) for m in range(8)})
    rows.update({r["key"]: r for r in answers[:k]})
    pilot.write_answers_file(path, rows)


def run(args):
    from mtgsim.experiment import _record
    from mtgsim.forge import find_install
    from mtgsim.runner import run_jobs
    rundir, out = Path(args.run).resolve(), Path(args.out)
    work = ROOT / "runs" / "attribute"
    (work / "a").mkdir(parents=True, exist_ok=True)
    (work / "s").mkdir(exist_ok=True)
    config = pilot.load_config(rundir)
    order = collections.defaultdict(dict)
    for row in pilot.read_jsonl(rundir / "decisions.jsonl"):
        order[row["game"]].pop(row["key"], None)
        order[row["game"]][row["key"]] = row
    answers = {g: list(rows.values()) for g, rows in order.items()}
    claude = pilot.finished(rundir)
    forge = {r["id"]: r for r in pilot.read_jsonl(rundir / "forge.jsonl")}
    done = {r["game"] for r in pilot.read_jsonl(out)} if out.exists() else set()
    games = [g for g in config["games"] if g["id"] not in done]
    random.Random(1).shuffle(games)  # a stopped run is then a random sample of the games
    if args.games:
        games = games[:args.games]
    state = {g["id"]: {"g": g, "k": 0, "last": None, "rows": []} for g in games}
    bad, count, started = [], [0, 0], time.time()

    def job_at(s):
        gid = s["g"]["id"]
        path = work / "a" / (pilot.slug(gid) + ".tsv")
        write_cut(path, answers.get(gid, []), s["k"])
        job = pilot.job_for(rundir, config, s["g"], path)
        job.snap_path = str(work / "s" / (pilot.slug(gid) + ".jsonl"))
        return job

    def same(rec, other):
        return (rec["winner_seat"], rec["turns"]) == (other["winner_seat"], other["turns"])

    def on_result(job, result):
        s, a = state[job.id], answers.get(job.id, [])
        rec, pil = _record(job, result), result.get("pilot") or {}
        count[0] += 1
        if rec["status"] != "ok" or pil.get("diverged") or pil.get("pending"):
            bad.append((job.id, s["k"], rec["status"], pil.get("diverged")))
            return None
        if s["k"] == 0 and not same(rec, forge[job.id]):
            bad.append((job.id, 0, "not the Forge arm's game"))
        if s["rows"]:
            s["rows"][-1]["winner_after"] = rec["winner_seat"]
        cut = next_cut(a, s["k"], {e["key"]: e["hash"] for e in pil.get("decisions") or []})
        if cut is None:
            if not same(rec, claude[job.id]):
                bad.append((job.id, s["k"], "not the Claude arm's game"))
            pilot.append_jsonl(out, s["rows"] or [{"game": job.id, "key": None}])
            count[1] += 1
            if count[1] % 10 == 0:
                print("%d of %d games done, %d replays, %.0f s, %d problems"
                      % (count[1], len(state), count[0], time.time() - started, len(bad)), flush=True)
            return None
        d, snap = a[cut - 1], {}
        for line in pilot.read_jsonl(job.snap_path)[1:]:
            if line.get("type") == "decision" and decision_key(line) == d["key"]:
                snap = line
        s["rows"].append({"game": job.id, "key": d["key"], "kind": d["kind"], "seat": int(d["seat"]),
                          "seats": s["g"]["seats"], "n": cut, "of": len(a), "turn": (snap.get("state") or {}).get("turn"),
                          "claude": d["payload"], "forge": snap.get("forge"), "winner_before": rec["winner_seat"]})
        s["k"] = cut
        return job_at(s)

    if state:
        run_jobs(find_install(), [job_at(s) for s in state.values()], on_result, workers=args.workers,
                 log_dir=work / "logs", profile_dir=rundir / "ai")
    print("finished: %d games, %d replays, %.0f s, %d problems" % (count[1], count[0], time.time() - started, len(bad)))
    for b in bad:
        print("  problem:", b)


def boot(values, reps=4000):
    rng, n = random.Random(1), len(values)
    draws = sorted(sum(rng.choices(values, k=n)) for _ in range(reps))
    return draws[int(.025 * reps)], draws[int(.975 * reps)]


def report(args):
    rows = [r for r in pilot.read_jsonl(args.out)]
    games = sorted({r["game"] for r in rows})
    rows = [r for r in rows if r["key"]]
    for r in rows:
        i = r["seats"].index(args.deck)
        r["effect"] = int(r["winner_after"] == i) - int(r["winner_before"] == i)
        r["side"] = args.deck if r["seat"] == i else "opponent"
        r["opp"] = r["seats"][1 - i]
    print("%d games, %d answers that changed the game; wins gained or lost by %s" % (len(games), len(rows), args.deck))
    tables = [("all", lambda r: "all"), ("seat", lambda r: r["side"]), ("seat, kind", lambda r: (r["side"], r["kind"])),
              ("opponent, seat", lambda r: (r["opp"], r["side"]))]
    for title, key in tables:
        print("\n%-44s %6s %5s %5s %5s   95%% interval of net" % (title, "rows", "won", "lost", "net"))
        groups = collections.defaultdict(list)
        for r in rows:
            groups[key(r)].append(r)
        for k, v in sorted(groups.items()):
            per = collections.Counter()
            for r in v:
                per[r["game"]] += r["effect"]
            lo, hi = boot([per[g] for g in games])
            print("%-44s %6d %5d %5d %+5d   %+d to %+d" % (" ".join(k) if isinstance(k, tuple) else k, len(v),
                  sum(r["effect"] > 0 for r in v), sum(r["effect"] < 0 for r in v), sum(r["effect"] for r in v), lo, hi))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("run")
    p.add_argument("run")
    p.add_argument("out")
    p.add_argument("--games", type=int, default=0, help="only this many games, picked at random")
    p.add_argument("-j", "--workers", type=int, default=4)
    p = sub.add_parser("report")
    p.add_argument("run")
    p.add_argument("out")
    p.add_argument("deck")
    args = ap.parse_args(argv)
    {"run": run, "report": report}[args.cmd](args)


if __name__ == "__main__":
    main()
