"""What the unpaid life for shock lands cost a pilot run: each affected plan replayed with and without the payment.

  land_cost.py run RUN OUT [-j 4]        two games per affected plan: Claude's answers up to and including the plan,
                                         Forge for the rest, once as the run played it and once with payland=KEY
  land_cost.py report RUN OUT DECK

Affected: a turn plan that plays a land with "you may pay 2 life" and has a "cannot pay the cost" fallback.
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
from attribute import boot, write_cut  # noqa: E402

SHOCKS = {"Blood Crypt", "Stomping Ground", "Overgrown Tomb", "Hallowed Fountain", "Watery Grave", "Steam Vents",
          "Temple Garden", "Sacred Foundry", "Godless Shrine", "Breeding Pool"}


def affected(rundir):
    order = collections.defaultdict(dict)
    for row in pilot.read_jsonl(rundir / "decisions.jsonl"):
        order[row["game"]].pop(row["key"], None)
        order[row["game"]][row["key"]] = row
    out = []
    for gid, g in sorted(pilot.finished(rundir).items()):
        rows = list(order[gid].values())
        failed = {f["key"]: sum("cannot pay" in r for r in f["reasons"]) for f in g["pilot"]["fallbacks"]}
        for i, r in enumerate(rows):
            if r["kind"] == "main" and failed.get(r["key"]) and r["payload"].split("|")[0][5:] in SHOCKS:
                out.append((gid, r["key"], rows, i + 1, int(r["seat"])))
    return out


def run(args):
    from mtgsim.forge import find_install
    from mtgsim.runner import run_jobs
    rundir, out = Path(args.run).resolve(), Path(args.out)
    work = ROOT / "runs" / "land-cost"
    (work / "last").mkdir(parents=True, exist_ok=True)
    config = pilot.load_config(rundir)
    games = {g["id"]: g for g in config["games"]}
    done = {(r["game"], r["key"], r["paid"]) for r in pilot.read_jsonl(out)} if out.exists() else set()
    jobs, plans = [], affected(rundir)
    random.Random(1).shuffle(plans)
    for gid, key, rows, k, seat in plans:
        path = work / ("%s_%s.tsv" % (pilot.slug(gid), key))
        write_cut(path, rows, k)
        for paid in (False, True):
            if (gid, key, paid) in done:
                continue
            job = pilot.job_for(rundir, config, games[gid], path)
            # job.id stays the game id (it is part of every decision hash) and snapshots stay on (keys count them)
            job.snap_path = str(work / "last" / ("%s_%s_%d.jsonl" % (pilot.slug(gid), key, paid)))
            job.pay_land = key if paid else ""
            job.meta = {"row": {"game": gid, "key": key, "paid": paid, "seat": seat, "seats": games[gid]["seats"]}}
            jobs.append(job)
    started, n = time.time(), [0]

    def on_result(job, result):
        pil = result.get("pilot") or {}
        fell = [e["fallbacks"] for e in pil.get("decisions") or [] if e["key"] == job.meta["row"]["key"]]
        pilot.append_jsonl(out, [dict(job.meta["row"], status=result.get("status"), diverged=pil.get("diverged"),
                                      winner=result.get("winner"), turns=result.get("turns"), fallbacks=fell[0] if fell else None)])
        n[0] += 1
        if n[0] % 100 == 0:
            print("%d of %d, %.0f s" % (n[0], len(jobs), time.time() - started), flush=True)

    print("%d plans, %d games to play" % (len(plans), len(jobs)), flush=True)
    run_jobs(find_install(), jobs, on_result, workers=args.workers, log_dir=work / "logs", profile_dir=rundir / "ai")
    print("finished, %.0f s" % (time.time() - started))


def report(args):
    pairs = collections.defaultdict(dict)
    for r in pilot.read_jsonl(args.out):
        pairs[r["game"], r["key"]][r["paid"]] = r
    pairs = {k: v for k, v in pairs.items() if len(v) == 2}
    print("statuses", dict(collections.Counter((r["status"], bool(r["diverged"])) for v in pairs.values() for r in v.values())))
    everything = collections.Counter()
    for side in ("deck", "opponent"):
        per, still, n, won, lost = collections.Counter(), 0, 0, 0, 0
        for (gid, _), v in pairs.items():
            i = v[True]["seats"].index(args.deck)
            if (v[True]["seat"] == i) != (side == "deck"):
                continue
            e = int(v[True]["winner"] == i) - int(v[False]["winner"] == i)
            per[gid] += e
            everything[gid] += e
            n, won, lost = n + 1, won + (e > 0), lost + (e < 0)
            still += any("cannot pay" in x for x in v[True]["fallbacks"] or [])
        lo, hi = boot([per[g] for g in per]) if per else (0, 0)
        print("%-8s %d plans, %d still fail with the life paid; %s's wins: +%d -%d, net %+d (95%% %+d to %+d)"
              % (side, n, still, args.deck, won, lost, won - lost, lo, hi))
    lo, hi = boot(list(everything.values()))
    print("both seats: net %+d wins (95%% %+d to %+d)" % (sum(everything.values()), lo, hi))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("run", "report"):
        p = sub.add_parser(name)
        p.add_argument("run")
        p.add_argument("out")
        if name == "run":
            p.add_argument("-j", "--workers", type=int, default=4)
        else:
            p.add_argument("deck")
    args = ap.parse_args(argv)
    {"run": run, "report": report}[args.cmd](args)


if __name__ == "__main__":
    main()
