"""The LLM pilot's orchestrator (docs/llm-pilot-plan.md, "Stage 0 design").

Claude subagents make the close decisions of real games. A game cannot wait for a subagent, so every
round replays each unfinished game from its seed with the answers given so far (ForgeBridge
``decide=`` / ``answers=``); a game stops at its first unanswered close decision ("pending") and
that decision becomes a case. The cases of a round are written as batch files for subagents; their
answers are parsed and appended to ``decisions.jsonl``; the next round replays again. A game is
finished when it plays to the end with every close decision answered.

Everything is in the run folder, so a run resumes from it (``collect``, then ``round``, after any
interruption). A stage's run folder lives in ``pilot/`` (``pilot/stage1``) and is committed after
every round; ``plan`` writes a .gitignore that leaves out snapshots/, logs/ and answers/, which every
replay rebuilds:

    pilot.json          what is played: games (id, seed, seat decks), decide=, guides, created
    decks/, ai/         the decks and AI profiles the games use (as in a matrix run)
    decisions.jsonl     append-only: one line per answered decision (game, key, hash, kind, seat, payload, ...)
    answers/            the driver's per-game answers files, rebuilt from decisions.jsonl before each round
    games.jsonl         finished games (status ok, timeout, error, or diverged), in mtgsim's record format
    rounds/RRR/         one folder per round: pending.jsonl, batches.json, batch-KK.txt (the case file),
                        batch-KK.answers.json (written by the subagent), collected.json once collected
    snapshots/          the decision snapshots of each game's latest replay

Commands (``python3 tools/llm_pilot/pilot.py CMD ...``):

    plan RUN --baseline BASE_RUN [--deck KEY] [--vs KEY ...] [-n N] [--seats 0,1] [--kinds ...]
        A pilot run of a baseline run's games (same ids, seeds, seats, decks and AI profiles), e.g.
        runs/rr18-cal for stage 1 and 2, or a step B run for the replay test. Checks every seed
        against experiment.game_seed and the deck files.
    plan RUN --meta decks/standard/meta --deck jund-sacrifice [--vs ...] -n N
        The same games planned from the deck folder alone (a new container without the baseline
        run); the seeds are those of `matrix DIR -n 30 --seed 1`.
    round RUN [--batch 10] [--workers N] [--oracle forge|alt] [--loop]
        Replay every unfinished game, then write this round's batches (or, with --oracle, answer the
        cases at once: "forge" with the baseline game's own choice, for the replay test; "alt" with
        another legal choice, for the enforcement test). --loop repeats until no game is pending.
    collect RUN [--model NAME]
        Parse the subagents' answer files of the latest round; append every batch whose answers all
        parse to decisions.jsonl. Prints the batches still to be (re)asked.
    status RUN
        Games finished and pending, decisions answered, fallbacks, and the next command.
    compare RUN
        The finished games against the baseline's records (the replay test).
    enforcement RUN
        After an --oracle alt run: whether every answer was carried out as given, or fell back with a reason.
"""

import argparse
import collections
import datetime
import hashlib
import json
import random
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tools" / "probe"))

from tools.llm_pilot.payload import (KINDS, PayloadError, check, decision_key,  # noqa: E402
                                     forge_payload, snapshot_target)

DEFAULT_KINDS = ",".join(KINDS)
GUIDES = ROOT / "probe" / "guides"
PROMPT = Path(__file__).resolve().parent / "answer_prompt.txt"


# ------------------------------------------------------------------ files

def read_jsonl(path):
    out = []
    path = Path(path)
    if not path.is_file():
        return out
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                out.append(json.loads(line))
            except ValueError:
                pass  # a line cut short by an interruption
    return out


def append_jsonl(path, rows):
    path = Path(path)
    if path.is_file() and path.stat().st_size:
        with open(path, "rb") as fh:
            fh.seek(-1, 2)
            torn = fh.read(1) != b"\n"  # a line cut short by an interruption must not swallow the next row
    else:
        torn = False
    with open(path, "a", encoding="utf-8") as fh:
        if torn:
            fh.write("\n")
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")


def slug(game_id):
    return re.sub(r"[^A-Za-z0-9_.-]", "_", game_id)


def load_config(run):
    return json.loads((Path(run) / "pilot.json").read_text())


def answers_by_game(run):
    """decisions.jsonl as {game: {key: row}}; a later line for the same key replaces an earlier one."""
    out = collections.defaultdict(dict)
    for row in read_jsonl(Path(run) / "decisions.jsonl"):
        out[row["game"]][row["key"]] = row
    return out


def write_answers_file(path, rows):
    lines = []
    for key in sorted(rows):
        r = rows[key]
        for field in (key, r["hash"], r["payload"]):
            if "\t" in field or "\n" in field:
                raise ValueError("tab or newline in an answer: %r" % (r,))
        lines.append("%s\t%s\t%s" % (key, r["hash"], r["payload"]))
    Path(path).write_text("".join(l + "\n" for l in lines), encoding="utf-8")


def finished(run):
    return {r["id"]: r for r in read_jsonl(Path(run) / "games.jsonl")}


def round_dirs(run):
    base = Path(run) / "rounds"
    return sorted(p for p in base.iterdir() if p.is_dir()) if base.is_dir() else []


# ------------------------------------------------------------------ plan

def _sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()[:16]


def plan_from_baseline(args):
    import shutil
    base = Path(args.baseline)
    records = [r for r in read_jsonl(base / "games.jsonl")]
    if not records:
        sys.exit("no games in %s" % base)
    keep = []
    for r in records:
        if args.deck and args.deck not in r["seats"]:
            continue
        if args.vs and not set(r["seats"]) & set(args.vs):
            continue
        if args.n is not None and r["game"] >= args.n:
            continue
        keep.append(r)
    keep.sort(key=lambda r: (r["a"], r["b"], r["game"]))
    run = Path(args.run)
    if (run / "pilot.json").exists():
        sys.exit("%s already has a pilot.json; resume it with `round`" % run)
    run.mkdir(parents=True, exist_ok=True)
    shutil.copytree(base / "decks", run / "decks", dirs_exist_ok=True)
    shutil.copytree(base / "ai", run / "ai", dirs_exist_ok=True)
    seeds_ok = check_seeds(base, keep)
    games = [{"id": r["id"], "seed": r["seed"], "seats": r["seats"], "a": r["a"], "b": r["b"], "game": r["game"]}
             for r in keep]
    write_config(run, args, games, str(base), seeds_ok)


def check_seeds(base, records):
    """Recomputes each game's seed from the run's deck entries (run.json) as matrix and gauntlet do."""
    from mtgsim.decks import deck_from_text
    from mtgsim.experiment import game_seed
    info = json.loads((Path(base) / "run.json").read_text())
    seed = info["options"]["seed"]
    decks = {}
    for e in info["entrants"]:
        text = "\n".join("%d %s" % (v, k) for k, v in e["main"].items())
        if e.get("side"):
            text += "\nSideboard\n" + "\n".join("%d %s" % (v, k) for k, v in e["side"].items())
        decks[e["key"]] = deck_from_text(text, name=e["name"])
    bad = []
    for r in records:
        a, b = decks[r["a"]], decks[r["b"]]
        if game_seed(seed, a, b, r["game"]) != r["seed"]:
            bad.append(r["id"])
    if bad:
        print("seed check: %d of %d games have seeds that do not follow from their decks, e.g. %s"
              % (len(bad), len(records), bad[:3]))
    else:
        print("seed check: all %d seeds follow from the decks and the run's base seed %d" % (len(records), seed))
    return not bad


def plan_from_meta(args):
    """The games of `matrix META -n 30 --seed 1` for the given decks, planned without the baseline run."""
    from mtgsim import experiment
    from mtgsim.carddb import load_database
    from mtgsim.cli import _read_manifest
    from mtgsim.decks import find_deck_files, load_deck
    from mtgsim.experiment import Entrant, RunOptions
    from mtgsim.forge import find_install
    install = find_install()
    db = load_database(install)
    folder = Path(args.meta)
    manifest = _read_manifest(folder)
    files = find_deck_files(folder)
    loaded = []
    for f in files:
        deck = load_deck(f, db)
        info = manifest.get(f.name, {})
        if info.get("name"):
            deck.name = str(info["name"])
        loaded.append(deck)
    keys = experiment.unique_keys(d.name for d in loaded)
    entrants = [Entrant(key=k, deck=d) for k, d in zip(keys, loaded)]
    run = Path(args.run)
    if (run / "pilot.json").exists():
        sys.exit("%s already has a pilot.json; resume it with `round`" % run)
    run.mkdir(parents=True, exist_ok=True)
    experiment.write_decks(entrants, run)
    options = RunOptions(games=args.n or 30, seed=args.seed)
    jobs = []
    for i, a in enumerate(entrants):
        for b in entrants[i + 1:]:
            if args.deck not in (a.key, b.key):
                continue
            if args.vs and not {a.key, b.key} & set(args.vs):
                continue
            jobs += experiment.plan_pairing(a, b, options, run)
    experiment.prepare_profiles(install, run, jobs)
    games = [{"id": j.id, "seed": j.seed, "seats": j.meta["seats"], "a": j.meta["a"], "b": j.meta["b"],
              "game": j.meta["game"]} for j in jobs]
    write_config(run, args, games, None, True)


def write_config(run, args, games, baseline, seeds_ok):
    guides = {}
    for g in games:
        for key in g["seats"]:
            path = GUIDES / (key + ".md")
            if path.is_file():
                guides[key] = _sha(path)
    missing = sorted({k for g in games for k in g["seats"]} - set(guides))
    if missing:
        print("warning: no guide in probe/guides for", ", ".join(missing))
    config = {
        "created": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "baseline": baseline,
        "seeds_checked": seeds_ok,
        "decide": "%s:%s" % (args.seats, args.kinds),
        "timeout": args.timeout,
        "guides": guides,
        "games": games,
    }
    (Path(run) / "pilot.json").write_text(json.dumps(config, indent=1) + "\n")
    (Path(run) / "decisions.jsonl").touch()
    # a stage's run folder is committed (pilot/stageN); what every replay rebuilds stays out of git
    (Path(run) / ".gitignore").write_text("snapshots/\nlogs/\nanswers/\n")
    print("planned %d games in %s (decide=%s)" % (len(games), run, config["decide"]))


# ------------------------------------------------------------------ rounds

def job_for(run, config, g, answers_path):
    from mtgsim.runner import Job
    run = Path(run).resolve()
    return Job(
        id=g["id"], seed=g["seed"], decks=[str(run / "decks" / (k + ".dck")) for k in g["seats"]],
        timeout=config.get("timeout", 180),
        snap_path=str(run / "snapshots" / (slug(g["id"]) + ".jsonl")),
        decide=config["decide"], answers_path=str(answers_path),
        meta={"a": g["a"], "b": g["b"], "game": g["game"], "seats": g["seats"]},
    )


def replay(run, workers=None, quiet=False):
    """Plays every unfinished game once with the answers so far. Returns the pending cases (one per game)."""
    from mtgsim.experiment import _record
    from mtgsim.forge import find_install
    from mtgsim.runner import run_jobs
    run = Path(run)
    config = load_config(run)
    done = finished(run)
    answers = answers_by_game(run)
    (run / "answers").mkdir(exist_ok=True)
    (run / "snapshots").mkdir(exist_ok=True)
    jobs = []
    for g in config["games"]:
        if g["id"] in done:
            continue
        path = run / "answers" / (slug(g["id"]) + ".tsv")
        write_answers_file(path, answers.get(g["id"], {}))
        jobs.append(job_for(run, config, g, path.resolve()))
    pending = []
    finished_rows = []

    def on_result(job, result):
        status = result.get("status")
        pilot = result.get("pilot") or {}
        if status == "pending" and pilot.get("pending"):
            case = dict(pilot["pending"])
            case["game"] = job.id
            case["head"] = pilot.get("game")
            pending.append(case)
            return
        record = _record(job, result)
        record["pilot"] = summarize(pilot, answers.get(job.id, {}))
        finished_rows.append(record)

    if jobs:
        run_jobs(find_install(), jobs, on_result, workers=workers, log_dir=run / "logs", profile_dir=run / "ai")
    append_jsonl(run / "games.jsonl", finished_rows)
    if not quiet:
        statuses = collections.Counter(r["status"] for r in finished_rows)
        print("replayed %d games: %d pending, %d finished %s" % (len(jobs), len(pending), len(finished_rows),
                                                               dict(statuses)))
    return sorted(pending, key=lambda c: c["game"])


def summarize(pilot, answers):
    """What the game's record keeps of the pilot: decisions per seat, close, answered, and every fallback."""
    entries = pilot.get("decisions") or []
    per_seat = collections.defaultdict(lambda: {"decisions": 0, "close": 0, "answered": 0, "fallbacks": 0})
    fallbacks = []
    for e in entries:
        s = per_seat[str(e["seat"])]
        s["decisions"] += 1
        s["close"] += e["close"]
        s["answered"] += e["answered"]
        if e["fallbacks"]:
            s["fallbacks"] += 1
            fallbacks.append({"key": e["key"], "kind": e["kind"], "seat": e["seat"], "reasons": e["fallbacks"]})
    return {"seats": dict(per_seat), "fallbacks": fallbacks, "diverged": pilot.get("diverged")}


def cmd_round(args):
    run = Path(args.run)
    while True:
        pending = replay(run, workers=args.workers)
        if not pending:
            print("no game is pending: the run is complete")
            return
        if args.oracle:
            answer_by_oracle(run, pending, args.oracle)
            if args.loop:
                continue
            return
        write_batches(run, pending, args.batch)
        return


# ------------------------------------------------------------------ batches for subagents

def kind_format(kind, ctx):
    if kind == "mulligan":
        m = ctx.get("mulligansSoFar", 0)
        return ('{"action": "keep"%s} or {"action": "mulligan"}'
                % (', "bottom": [<the %d card name%s you put on the bottom>]' % (m, "" if m == 1 else "s") if m else ""))
    if kind == "main":
        return ('{"land": "<land name>" or null for no land, "cast": [{"card": "<name>", "timing": "before" | '
                '"during" | "after" (combat), "target": "#<id>" | "opponent" | "me" | null}, ...]} '
                '(an empty "cast" list holds everything)')
    if kind == "endstep":
        return '{"cast": [{"card": "<name>", "target": "#<id>" | "opponent" | "me" | null}, ...]} (empty: cast nothing)'
    if kind == "attack":
        return ('{"attackers": [{"id": <id>, "target": "opponent" or the planeswalker\'s id}, ...]} '
                '(empty: no attack)')
    if kind == "block":
        return '{"blocks": [{"blocker": <your id>, "attacker": <attacker id>}, ...]} (empty: no blocks)'
    if kind == "counter":
        return '{"action": "pass"} or {"action": "counter", "with": "<card name>"}'
    raise ValueError(kind)


def render_case(cid, case):
    from make_cases import case_text
    d = case["decision"]
    text = case_text(cid, d, case["head"])
    text = re.sub(r" Answer as: [^\n]*", "", text)
    return text + "\nANSWER FORMAT: " + kind_format(d["kind"], d["context"])


def write_batches(run, pending, size):
    from make_cases import Cards, names_in
    run = Path(run)
    rnd = len(round_dirs(run)) + 1
    folder = run / "rounds" / ("%03d" % rnd)
    folder.mkdir(parents=True)
    append_jsonl(folder / "pending.jsonl", pending)
    by_deck = collections.defaultdict(list)
    for c in pending:
        by_deck[c["decision"]["deck"]].append(c)
    cards = Cards()
    prompt = PROMPT.read_text()
    batches = []
    for deck in sorted(by_deck):
        cases = by_deck[deck]
        for start in range(0, len(cases), size):
            chunk = cases[start:start + size]
            k = len(batches) + 1
            texts, names, meta = [], set(), []
            for c in chunk:
                cid = "R%03dC%03d" % (rnd, sum(len(b["cases"]) for b in batches) + len(meta) + 1)
                texts.append(render_case(cid, c))
                names |= names_in(c["decision"], c["head"])
                d = c["decision"]
                meta.append({"case": cid, "game": c["game"], "key": c["key"], "hash": c["hash"], "kind": d["kind"],
                             "seat": d["seat"], "deck": d["deck"], "context": d["context"],
                             "hand": d["state"]["you"].get("hand", [])})
            key = deck_key(run, chunk[0])
            guide = (GUIDES / (key + ".md")).read_text() if key and (GUIDES / (key + ".md")).is_file() else ""
            gloss = [t for t in (cards.text(n) for n in sorted(names)) if t]
            body = ("YOUR DECK'S GUIDE (%s)\n\n%s\n\n\nCARD REFERENCE (Oracle text of every card named in this file)\n\n%s"
                    "\n\n\nCASES\n\n%s\n" % (deck, guide.strip(), "\n\n".join(gloss), "\n\n".join(texts)))
            name = "batch-%02d" % k
            (folder / (name + ".txt")).write_text(body, encoding="utf-8")
            batches.append({"batch": name, "deck": deck, "file": str((folder / (name + ".txt")).resolve()),
                            "answers": str((folder / (name + ".answers.json")).resolve()), "cases": meta})
    (folder / "batches.json").write_text(json.dumps(batches, indent=1) + "\n")
    print("round %d: %d cases in %d batches in %s" % (rnd, len(pending), len(batches), folder))
    for b in batches:
        print("  %s  %s  (%d cases)" % (b["batch"], b["deck"], len(b["cases"])))
    print("Give each batch to a fresh subagent with the prompt from `pilot.py prompt %s BATCH`, then run "
          "`pilot.py collect %s`." % (run, run))


def deck_key(run, case):
    seat = case["decision"]["seat"]
    config = load_config(run)
    for g in config["games"]:
        if g["id"] == case["game"]:
            return g["seats"][seat]
    return None


def cmd_prompt(args):
    folder = round_dirs(args.run)[-1]
    batches = json.loads((folder / "batches.json").read_text())
    for b in batches:
        if b["batch"] == args.batch or args.batch == "all":
            print(PROMPT.read_text().replace("{PATH}", b["file"]).replace("{OUT}", b["answers"]))
            if args.batch != "all":
                return


# ------------------------------------------------------------------ answers -> payloads

def _card(name):
    if not isinstance(name, str) or not name.strip():
        raise PayloadError("missing card name")
    return name.strip()


def _target(t):
    if t is None or t == "":
        return ""
    t = str(t).strip()
    if t.lower() in ("opponent", "opp"):
        return "opp"
    if t.lower() in ("me", "you", "myself"):
        return "me"
    m = re.fullmatch(r"#?(\d+)", t)
    if m:
        return m.group(1)
    raise PayloadError("bad target %r" % (t,))


def _id(v):
    m = re.fullmatch(r"#?(\d+)", str(v).strip())
    if not m:
        raise PayloadError("bad id %r" % (v,))
    return m.group(1)


def answer_payload(meta, ans):
    """A subagent's JSON answer to one case as the driver's payload (raises PayloadError)."""
    kind, ctx = meta["kind"], meta["context"]
    if not isinstance(ans, dict):
        raise PayloadError("answer is not an object")
    if kind == "mulligan":
        action = str(ans.get("action", "")).lower()
        if action == "mulligan":
            return check(kind, "mulligan")
        if action != "keep":
            raise PayloadError("action must be keep or mulligan")
        m = ctx.get("mulligansSoFar", 0)
        bottom = [_card(n) for n in ans.get("bottom") or []]
        if len(bottom) != m:
            raise PayloadError("keep after %d mulligans names %d cards to bottom" % (m, len(bottom)))
        hand = collections.Counter(meta["hand"])
        if collections.Counter(bottom) - hand:
            raise PayloadError("bottom cards not in hand: %s" % sorted(collections.Counter(bottom) - hand))
        return check(kind, "keep|bottom=" + ";".join(bottom) if bottom else "keep")
    if kind == "attack":
        items = []
        for a in ans.get("attackers") or []:
            ident = _id(a.get("id") if isinstance(a, dict) else a)
            if int(ident) not in ctx["canAttack"]:
                raise PayloadError("#%s cannot attack" % ident)
            t = a.get("target", "opponent") if isinstance(a, dict) else "opponent"
            t = "opp" if t in (None, "", "opponent", "opp") else _id(t)
            items.append("%s>%s" % (ident, t))
        return check(kind, "attack=" + ";".join(items))
    if kind == "block":
        attackers = {a["id"] for a in ctx["attackers"]}
        items = []
        for b in ans.get("blocks") or []:
            blocker, attacker = _id(b["blocker"]), _id(b["attacker"])
            if int(attacker) not in attackers:
                raise PayloadError("#%s is not attacking" % attacker)
            items.append("%s>%s" % (blocker, attacker))
        return check(kind, "block=" + ";".join(items))
    if kind == "counter":
        action = str(ans.get("action", "")).lower()
        if action == "pass":
            return check(kind, "pass")
        if action != "counter":
            raise PayloadError("action must be pass or counter")
        name = _card(ans.get("with"))
        if name not in ctx["castableCounters"]:
            raise PayloadError("%s is not one of the castable counterspells" % name)
        return check(kind, "counter=" + name)
    if kind in ("main", "endstep"):
        casts = []
        for c in ans.get("cast") or []:
            if not isinstance(c, dict):
                raise PayloadError("cast entries are objects")
            name = _card(c.get("card"))
            timing = ""
            if kind == "main":
                timing = str(c.get("timing", "before")).lower()
                timing = {"before combat": "before", "after combat": "after", "during combat": "during"}.get(timing, timing)
            casts.append("%s@%s@%s" % (name, timing, _target(c.get("target"))))
        payload = "cast=" + ";".join(casts)
        if kind == "main":
            land = ans.get("land")
            land = "-" if land in (None, "", "none", "None") else _card(land)
            payload = "land=%s|%s" % (land, payload)
        return check(kind, payload)
    raise PayloadError("unknown kind %r" % kind)


def cmd_collect(args):
    run = Path(args.run)
    if not round_dirs(run) or not (round_dirs(run)[-1] / "batches.json").is_file():
        print("no round with batches yet: next is `pilot.py round %s`" % run)
        return
    folder = round_dirs(run)[-1]
    batches = json.loads((folder / "batches.json").read_text())
    done = json.loads((folder / "collected.json").read_text()) if (folder / "collected.json").is_file() else []
    todo = []
    for b in batches:
        if b["batch"] in done:
            continue
        path = Path(b["answers"])
        if not path.is_file():
            todo.append((b["batch"], "no answer file"))
            continue
        try:
            rows = parse_answer_file(path, b, args.model)
        except (ValueError, PayloadError, KeyError, TypeError) as exc:
            todo.append((b["batch"], "bad answers: %s" % exc))
            continue
        append_jsonl(run / "decisions.jsonl", rows)
        done.append(b["batch"])
        (folder / "collected.json").write_text(json.dumps(done) + "\n")
    print("round %s: %d of %d batches collected" % (folder.name, len(done), len(batches)))
    for name, why in todo:
        print("  ask again: %s (%s)" % (name, why))
    if not todo:
        print("next: `pilot.py round %s`" % run)


def unnamed_targets(ans, case_text):
    """The answer with a target given by name set to null when that card has no id in the case.

    Cards in hand and in graveyards are listed without ids, so a plan such as "cast Elusive Otter,
    then Wild Ride on it" cannot name its target; null leaves the target to Forge, which the
    format allows. A name that does have an id is left alone, and rejected as before.
    """
    if not isinstance(ans, dict) or not isinstance(ans.get("cast"), list):
        return ans
    casts = []
    for c in ans["cast"]:
        t = c.get("target") if isinstance(c, dict) else None
        if isinstance(t, str):
            try:
                _target(t)
            except PayloadError:
                name = t.strip()
                if name and name in case_text and not re.search(r"#\d+ " + re.escape(name), case_text):
                    c = dict(c, target=None)
        casts.append(c)
    return dict(ans, cast=casts)


def case_texts(batch):
    """The text of each case of a batch, by case name ({} when the batch file is gone)."""
    path = Path(batch.get("file") or "")
    if not path.is_file():
        return {}
    parts = re.split(r"^=== CASE (\S+) ===$", path.read_text(encoding="utf-8"), flags=re.M)
    return dict(zip(parts[1::2], parts[2::2]))


def parse_answer_file(path, batch, model):
    text = Path(path).read_text(encoding="utf-8").strip()
    m = re.search(r"\[.*\]", text, re.S)
    if not m:
        raise ValueError("no JSON array")
    answers = json.loads(m.group(0))
    by_case = {}
    for a in answers:
        by_case[str(a.get("case"))] = a
    rows, texts = [], case_texts(batch)
    for meta in batch["cases"]:
        a = by_case.get(meta["case"])
        if a is None:
            raise ValueError("no answer for %s" % meta["case"])
        try:
            payload = answer_payload(meta, unnamed_targets(a.get("answer"), texts.get(meta["case"], "")))
        except PayloadError as exc:
            raise PayloadError("%s: %s" % (meta["case"], exc))
        rows.append({"game": meta["game"], "key": meta["key"], "hash": meta["hash"], "kind": meta["kind"],
                     "seat": meta["seat"], "deck": meta["deck"], "payload": payload, "case": meta["case"],
                     "batch": batch["batch"], "source": "claude", "model": model,
                     "answer": a.get("answer"), "reason": a.get("reason")})
    return rows


# ------------------------------------------------------------------ oracles (tests without Claude)

def baseline_decisions(config, game_id):
    """The baseline run's snapshot decisions of one game, by driver key."""
    base = config.get("baseline")
    if not base:
        sys.exit("--oracle forge needs a run planned with --baseline")
    a, b, i = game_id.split("|")[:3]
    path = Path(base) / "snapshots" / ("%s__%s__%04d.jsonl" % (a, b, int(i)))
    lines = read_jsonl(path)
    if not lines:
        sys.exit("no baseline snapshots for %s (%s): the baseline run needs --snapshots" % (game_id, path))
    return {decision_key(d): d for d in lines[1:]}


def alt_payload(case, rng):
    """Another legal-looking choice than Forge would make, for the enforcement test (seeded by the case hash)."""
    d = case["decision"]
    kind, ctx, you = d["kind"], d["context"], d["state"]["you"]
    if kind == "mulligan":
        m = ctx["mulligansSoFar"]
        if m < 2 and rng.random() < 0.5:
            return "mulligan"
        hand = list(you["hand"])
        rng.shuffle(hand)
        return "keep|bottom=" + ";".join(hand[:m]) if m else "keep"
    if kind == "attack":
        ids = [i for i in ctx["canAttack"] if rng.random() < 0.5]
        return "attack=" + ";".join("%s>opp" % i for i in ids)
    if kind == "block":
        mine = [p["id"] for p in you["battlefield"] if "Creature" in p["types"] and not p["tapped"]]
        items = []
        for b in mine:
            if rng.random() < 0.5 and ctx["attackers"]:
                items.append("%s>%s" % (b, rng.choice(ctx["attackers"])["id"]))
        return "block=" + ";".join(items)
    if kind == "counter":
        return "counter=" + rng.choice(ctx["castableCounters"]) if rng.random() < 0.5 else "pass"
    cards = __import__("make_cases").Cards() if not hasattr(alt_payload, "cards") else alt_payload.cards
    alt_payload.cards = cards
    if kind == "main":
        lands = [c for c in you["hand"] if cards.is_land(c)]
        mana = you["manaOpen"] + (1 if lands and you["landsPlayedThisTurn"] == 0 else 0)
        spells = sorted({c for c in you["hand"] if not cards.is_land(c) and cards.cmc(c) <= mana})
        land = rng.choice(lands) if lands and rng.random() < 0.8 else "-"
        pick = [c for c in spells if rng.random() < 0.5]
        return "land=%s|cast=%s" % (land, ";".join("%s@%s@" % (c, rng.choice(["before", "after"])) for c in pick))
    if kind == "endstep":
        pick = [c for c in ctx["castable"] if rng.random() < 0.5]
        return "cast=" + ";".join("%s@@" % c for c in pick)
    return "forge"


def answer_by_oracle(run, pending, oracle):
    config = load_config(run)
    rows = []
    for c in pending:
        d = c["decision"]
        if oracle == "forge":
            base = baseline_decisions(config, c["game"]).get(c["key"])
            payload = forge_payload(base) if base else "forge"
        elif oracle == "alt":
            payload = alt_payload(c, random.Random(c["hash"]))
        else:
            sys.exit("unknown oracle %r" % oracle)
        rows.append({"game": c["game"], "key": c["key"], "hash": c["hash"], "kind": d["kind"], "seat": d["seat"],
                     "deck": d["deck"], "payload": check(d["kind"], payload), "source": "oracle-" + oracle})
    append_jsonl(Path(run) / "decisions.jsonl", rows)
    print("oracle %s answered %d cases" % (oracle, len(rows)))


# ------------------------------------------------------------------ reports

def cmd_status(args):
    run = Path(args.run)
    config = load_config(run)
    done = finished(run)
    rows = read_jsonl(run / "decisions.jsonl")
    statuses = collections.Counter(r["status"] for r in done.values())
    print("%s: %d games planned, %d finished %s, %d still to play" % (
        run, len(config["games"]), len(done), dict(statuses), len(config["games"]) - len(done)))
    print("decisions answered: %d %s" % (len(rows), dict(collections.Counter(r["source"] for r in rows))))
    seats = collections.Counter()
    fb = collections.Counter()
    for r in done.values():
        for s, v in (r.get("pilot") or {}).get("seats", {}).items():
            for k, n in v.items():
                seats[k] += n
        for f in (r.get("pilot") or {}).get("fallbacks", []):
            fb[f["kind"]] += 1
    if done:
        n = len(done)
        print("per finished game (both seats): %.1f decisions, %.1f close, %.1f answered, %.2f with a fallback"
              % (seats["decisions"] / n, seats["close"] / n, seats["answered"] / n, seats["fallbacks"] / n))
        if fb:
            print("fallbacks by kind:", dict(fb))
    rounds = round_dirs(run)
    if rounds:
        last = rounds[-1]
        batches = json.loads((last / "batches.json").read_text()) if (last / "batches.json").is_file() else []
        got = json.loads((last / "collected.json").read_text()) if (last / "collected.json").is_file() else []
        if batches and len(got) < len(batches):
            print("round %s: %d of %d batches collected; next: ask the rest, then `pilot.py collect %s`"
                  % (last.name, len(got), len(batches), run))
            return
    if len(done) < len(config["games"]):
        print("next: `python3 tools/llm_pilot/pilot.py round %s`" % run)


def cmd_enforcement(args):
    """Each answered decision of the finished games against what the game's snapshots say happened."""
    run = Path(args.run)
    answers = answers_by_game(run)
    done = finished(run)
    total = collections.Counter()
    problems = []
    for gid, rec in sorted(done.items()):
        snaps = {decision_key(d): d for d in read_jsonl(run / "snapshots" / (slug(gid) + ".jsonl"))[1:]}
        fb = {f["key"]: f["reasons"] for f in (rec.get("pilot") or {}).get("fallbacks", [])}
        for key, row in answers.get(gid, {}).items():
            d = snaps.get(key)
            if d is None or row["payload"] == "forge":
                continue
            ok, why = carried_out(row["kind"], row["payload"], d, last_turn=d["state"].get("turn") == rec.get("turns"))
            total[(row["kind"], "as given" if ok else ("fallback" if key in fb else "NOT CARRIED OUT"))] += 1
            if not ok and key not in fb:
                problems.append((gid, key, row["payload"], why))
    for (kind, verdict), n in sorted(total.items()):
        print("%-9s %-16s %d" % (kind, verdict, n))
    for p in problems[:30]:
        print("  not carried out without a fallback: %s %s %s (%s)" % p)
    print("%d answers not carried out and not explained by a fallback" % len(problems))
    return 1 if problems else 0


def cmd_compare(args):
    """The finished games against the baseline run's records (the replay test: every one must be identical)."""
    run = Path(args.run)
    config = load_config(run)
    if not config.get("baseline"):
        sys.exit("compare needs a run planned with --baseline")
    base = {r["id"]: r for r in read_jsonl(Path(config["baseline"]) / "games.jsonl")}
    fields = ("status", "winner_seat", "first_seat", "turns", "end_reason", "players")
    same, differ = 0, []
    for gid, rec in sorted(finished(run).items()):
        b = base.get(gid)
        bad = [f for f in fields if b is None or rec.get(f) != b.get(f)]
        if bad:
            differ.append((gid, rec["status"], bad))
        else:
            same += 1
    print("%d finished games identical to the baseline, %d differ" % (same, len(differ)))
    for d in differ[:30]:
        print("  %s (status %s): %s" % d)
    return 1 if differ else 0


def carried_out(kind, payload, d, last_turn=False):
    """Whether the snapshot's record of what happened matches the payload; (ok, reason).

    ``last_turn``: the game ended in this decision's turn, so its "after combat" items may never have come due."""
    fo = d.get("forge") or {}
    if kind == "mulligan":
        got = forge_payload(d)
        want = payload
        if want.startswith("keep|bottom=") and got.startswith("keep|bottom="):
            return sorted(want[12:].split(";")) == sorted(got[12:].split(";")), got
        return got == want, got
    if kind == "attack":
        want = set(filter(None, payload[7:].split(";")))
        got = set(filter(None, forge_payload(d)[7:].split(";")))
        return want == got, sorted(got)
    if kind == "block":
        want = set(filter(None, payload[6:].split(";")))
        got = set(filter(None, forge_payload(d)[6:].split(";")))
        return want == got, sorted(got)
    if kind == "counter":
        got = forge_payload(d)
        return (got == payload) if payload != "pass" else got == "pass", got
    if kind in ("main", "endstep"):
        parts = dict(p.split("=", 1) for p in payload.split("|"))
        names = collections.Counter(it.split("@")[0] for it in filter(None, parts["cast"].split(";")))
        cast = collections.Counter(c["name"] for c in fo.get("cast", []))
        extra = cast - names
        if extra:
            return False, "cast outside the plan: %s" % sorted(extra)
        forced = collections.Counter(it.split("@")[0] for it in filter(None, parts["cast"].split(";"))
                                     if it.split("@")[1] in ("before", "") or it.split("@")[1] == "after" and not last_turn)
        missing = forced - cast
        if missing:
            return False, "planned but not cast: %s" % sorted(missing)
        if kind == "main" and "land" in parts:
            lands = fo.get("lands", [])
            if parts["land"] == "-" and lands:
                return False, "land played against the plan: %s" % lands
            if parts["land"] != "-" and parts["land"] not in lands:
                return False, "land not played: %s (played %s)" % (parts["land"], lands)
        return True, ""
    return True, ""


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("plan")
    p.add_argument("run")
    p.add_argument("--baseline")
    p.add_argument("--meta")
    p.add_argument("--deck")
    p.add_argument("--vs", nargs="*", default=[])
    p.add_argument("-n", type=int, default=None, help="games per pairing (the first N of the baseline's)")
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--seats", default="0,1")
    p.add_argument("--kinds", default=DEFAULT_KINDS)
    p.add_argument("--timeout", type=int, default=180)
    p = sub.add_parser("round")
    p.add_argument("run")
    p.add_argument("--batch", type=int, default=10)
    p.add_argument("--workers", type=int, default=None)
    p.add_argument("--oracle", choices=["forge", "alt"])
    p.add_argument("--loop", action="store_true")
    p = sub.add_parser("collect")
    p.add_argument("run")
    p.add_argument("--model", default="session model")
    p = sub.add_parser("prompt")
    p.add_argument("run")
    p.add_argument("batch")
    p = sub.add_parser("status")
    p.add_argument("run")
    p = sub.add_parser("enforcement")
    p.add_argument("run")
    p = sub.add_parser("compare")
    p.add_argument("run")
    args = ap.parse_args(argv)
    if args.cmd == "plan":
        for k in args.kinds.split(","):
            if k not in KINDS:
                ap.error("unknown kind %r" % k)
        if args.baseline:
            plan_from_baseline(args)
        elif args.meta and args.deck:
            plan_from_meta(args)
        else:
            ap.error("plan needs --baseline, or --meta with --deck")
        return 0
    return {"round": cmd_round, "collect": cmd_collect, "prompt": cmd_prompt, "status": cmd_status,
            "enforcement": cmd_enforcement, "compare": cmd_compare}[args.cmd](args) or 0


if __name__ == "__main__":
    sys.exit(main())
