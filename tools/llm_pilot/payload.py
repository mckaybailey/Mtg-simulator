"""The driver's answer payloads (mtgsim/bridge/AGENTS.md, "LLM pilot"): grammar, checking, and Forge's choice as one.

One payload answers one decision:

    mulligan  keep | keep|bottom=A;B | mulligan
    attack    attack=ID>opp;ID>PLANESWALKER_ID      (attack= : no attack)
    block     block=BLOCKER>ATTACKER;...             (block= : no blocks)
    counter   pass | counter=NAME
    main      [land=NAME|land=-|]cast=NAME@before|during|after@TARGET;...
    endstep   cast=NAME@@TARGET;...
    any kind  forge                                  (Forge decides)

Targets are card ids, ``opp`` or ``me`` (or empty: Forge picks). Card names never contain | ; @ or tabs.
"""

import re

KINDS = ("mulligan", "main", "attack", "block", "counter", "endstep")
TIMINGS = ("before", "during", "after")
FORBIDDEN = set("|;@\t\n")


class PayloadError(ValueError):
    pass


def _name(name):
    if not name or set(name) & FORBIDDEN:
        raise PayloadError("bad card name %r" % (name,))
    return name


def _target(t):
    if t in ("", "opp", "me") or re.fullmatch(r"\d+", t):
        return t
    raise PayloadError("bad target %r" % (t,))


def check(kind, payload):
    """Raises PayloadError unless ``payload`` is a well-formed answer to a decision of ``kind``; returns it."""
    if kind not in KINDS:
        raise PayloadError("unknown kind %r" % (kind,))
    if payload == "forge":
        return payload
    if kind == "mulligan":
        if payload in ("keep", "mulligan"):
            return payload
        if payload.startswith("keep|bottom="):
            for n in payload[len("keep|bottom="):].split(";"):
                _name(n)
            return payload
        raise PayloadError("not a mulligan answer: %r" % payload)
    if kind == "attack":
        if not payload.startswith("attack="):
            raise PayloadError("not an attack answer: %r" % payload)
        seen = set()
        for it in filter(None, payload[7:].split(";")):
            m = re.fullmatch(r"(\d+)>(opp|\d+)", it)
            if not m or m.group(1) in seen:
                raise PayloadError("bad attacker %r" % it)
            seen.add(m.group(1))
        return payload
    if kind == "block":
        if not payload.startswith("block="):
            raise PayloadError("not a block answer: %r" % payload)
        for it in filter(None, payload[6:].split(";")):
            if not re.fullmatch(r"\d+>\d+", it):
                raise PayloadError("bad block %r" % it)
        return payload
    if kind == "counter":
        if payload == "pass":
            return payload
        if payload.startswith("counter="):
            _name(payload[8:])
            return payload
        raise PayloadError("not a counter answer: %r" % payload)
    # main, endstep
    parts = payload.split("|")
    lands = [p for p in parts if p.startswith("land=")]
    casts = [p for p in parts if p.startswith("cast=")]
    if len(lands) + len(casts) != len(parts) or len(casts) != 1 or len(lands) > 1:
        raise PayloadError("expected [land=...|]cast=...: %r" % payload)
    if lands:
        if kind != "main":
            raise PayloadError("an end step answer plays no land: %r" % payload)
        land = lands[0][5:]
        if land != "-":
            _name(land)
    for it in filter(None, casts[0][5:].split(";")):
        f = it.split("@")
        if len(f) != 3:
            raise PayloadError("bad cast %r" % it)
        _name(f[0])
        if kind == "main" and f[1] not in TIMINGS:
            raise PayloadError("bad timing %r" % it)
        if kind == "endstep" and f[1]:
            raise PayloadError("an end step cast has no timing: %r" % it)
        _target(f[2])
    return payload


def snapshot_target(targets):
    """The first target of a snapshot's cast entry in payload form ("" when there is none or it is not a card/player)."""
    for t in targets or []:
        if t == "opponent":
            return "opp"
        if t == "you":
            return "me"
        m = re.search(r"\((\d+)\)$", t)
        if m and not t.startswith("spell "):
            return m.group(1)
    return ""


def timing_of(phase):
    return {"MAIN1": "before", "MAIN2": "after"}.get(phase, "during")


def forge_payload(d):
    """Forge's own choice in a snapshot decision line as a payload ("forge" when it is not recorded)."""
    kind, fo = d["kind"], d.get("forge") or {}
    if "unresolved" in fo or not fo:
        return "forge"
    if kind == "mulligan":
        if fo.get("action") == "mulligan":
            return "mulligan"
        bottom = fo.get("bottom") or []
        return "keep|bottom=" + ";".join(bottom) if bottom else "keep"
    if kind == "attack":
        walkers = {}
        for p in d["state"]["opponent"]["battlefield"]:
            if "Planeswalker" in p["types"] or "Battle" in p["types"]:
                walkers.setdefault(p["name"], p["id"])
        items = []
        for a in fo["attackers"]:
            where = "opp" if a["attacking"] == "opponent" else str(walkers.get(a["attacking"], ""))
            if not where:
                return "forge"
            items.append("%s>%s" % (a["id"], where))
        return "attack=" + ";".join(items)
    if kind == "block":
        return "block=" + ";".join("%s>%s" % (b["blocker"], b["attacker"]) for b in fo["blocks"])
    if kind == "counter":
        return "counter=" + fo["with"] if fo.get("action") == "counter" else "pass"
    if kind == "main":
        lands = fo.get("lands") or []
        casts = ["%s@%s@%s" % (c["name"], timing_of(c.get("phase")), snapshot_target(c.get("targets")))
                 for c in fo.get("cast") or []]
        return "land=%s|cast=%s" % (lands[0] if lands else "-", ";".join(casts))
    if kind == "endstep":
        return "cast=" + ";".join("%s@@%s" % (c["name"], snapshot_target(c.get("targets"))) for c in fo.get("cast") or [])
    raise PayloadError("unknown kind %r" % kind)


def decision_key(d):
    """The driver's key of a snapshot decision: n<N>, or m<seat>.<mulligans so far> for a mulligan."""
    if d["kind"] == "mulligan":
        return "m%d.%d" % (d["seat"], d["context"]["mulligansSoFar"])
    return "n%d" % d["n"]
