"""The LLM pilot's orchestrator (tools/llm_pilot): payload grammar, answers, the decision log. No Forge needed."""

import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tools" / "probe"))

from mtgsim.runner import Job  # noqa: E402
from tools.llm_pilot import pilot  # noqa: E402
from tools.llm_pilot.payload import (PayloadError, check, decision_key, forge_payload,  # noqa: E402
                                     snapshot_target)


def decision(kind, forge, context=None, n=7, seat=0, hand=None, opp_battlefield=None):
    return {"type": "decision", "n": n, "kind": kind, "seat": seat, "deck": "A", "opponentDeck": "B",
            "context": context or {}, "forge": forge,
            "state": {"you": {"hand": hand or [], "battlefield": []},
                      "opponent": {"battlefield": opp_battlefield or []}}}


class PayloadGrammarTest(unittest.TestCase):
    def test_well_formed(self):
        for kind, payload in [
            ("mulligan", "keep"), ("mulligan", "mulligan"), ("mulligan", "keep|bottom=Forest;Swamp"),
            ("attack", "attack="), ("attack", "attack=12>opp;13>40"), ("block", "block="), ("block", "block=5>9;6>9"),
            ("counter", "pass"), ("counter", "counter=Spell Pierce"),
            ("main", "land=-|cast="), ("main", "land=Forest|cast=Llanowar Elves@before@;Torch the Tower@after@31"),
            ("main", "cast=Shock@during@opp"), ("endstep", "cast="), ("endstep", "cast=Opt@@me"),
            ("block", "forge"),
        ]:
            self.assertEqual(check(kind, payload), payload)

    def test_malformed(self):
        for kind, payload in [
            ("mulligan", "keep|bottom="), ("mulligan", "maybe"), ("attack", "12>opp"), ("attack", "attack=12>you"),
            ("attack", "attack=12>opp;12>opp"), ("block", "block=a>b"), ("counter", "counter="),
            ("main", "land=Forest"), ("main", "cast=Shock@later@"), ("main", "cast=Shock@before@player"),
            ("main", "land=A|land=B|cast="), ("endstep", "land=Forest|cast="), ("endstep", "cast=Opt@before@"),
            ("upkeep", "cast="),
        ]:
            with self.assertRaises(PayloadError, msg=(kind, payload)):
                check(kind, payload)

    def test_snapshot_targets(self):
        self.assertEqual(snapshot_target(["Grizzly Bears (31)"]), "31")
        self.assertEqual(snapshot_target(["opponent"]), "opp")
        self.assertEqual(snapshot_target(["you"]), "me")
        self.assertEqual(snapshot_target(["spell Opt (12)"]), "")
        self.assertEqual(snapshot_target([]), "")


class ForgePayloadTest(unittest.TestCase):
    def test_each_kind(self):
        self.assertEqual(forge_payload(decision("mulligan", {"action": "mulligan"})), "mulligan")
        self.assertEqual(forge_payload(decision("mulligan", {"action": "keep", "bottom": []})), "keep")
        self.assertEqual(forge_payload(decision("mulligan", {"action": "keep", "bottom": ["Forest"]})),
                         "keep|bottom=Forest")
        walker = [{"id": 40, "name": "Liliana the Faultless", "types": "Legendary Planeswalker - Liliana"}]
        self.assertEqual(forge_payload(decision("attack", {"attackers": [
            {"id": 3, "name": "X", "attacking": "opponent"},
            {"id": 4, "name": "Y", "attacking": "Liliana the Faultless"}]}, opp_battlefield=walker)),
            "attack=3>opp;4>40")
        self.assertEqual(forge_payload(decision("attack", {"attackers": []})), "attack=")
        self.assertEqual(forge_payload(decision("block", {"blocks": [{"blocker": 5, "name": "Z", "attacker": 9}]})),
                         "block=5>9")
        self.assertEqual(forge_payload(decision("counter", {"action": "counter", "with": "Negate"})), "counter=Negate")
        self.assertEqual(forge_payload(decision("counter", {"action": "pass", "result": "resolved"})), "pass")
        self.assertEqual(forge_payload(decision("main", {"cast": [
            {"name": "Shock", "phase": "MAIN1", "targets": ["Bear (9)"]},
            {"name": "Opt", "phase": "COMBAT_DECLARE_BLOCKERS", "targets": []},
            {"name": "Duress", "phase": "MAIN2", "targets": ["opponent"]}], "lands": ["Forest"], "manaOpenAtCleanup": 0})),
            "land=Forest|cast=Shock@before@9;Opt@during@;Duress@after@opp")
        self.assertEqual(forge_payload(decision("main", {"cast": [], "lands": []})), "land=-|cast=")
        self.assertEqual(forge_payload(decision("endstep", {"cast": [{"name": "Opt", "targets": []}], "lands": []})),
                         "cast=Opt@@")
        self.assertEqual(forge_payload(decision("block", {"unresolved": "game ended"})), "forge")

    def test_keys(self):
        self.assertEqual(decision_key(decision("main", {}, n=12)), "n12")
        self.assertEqual(decision_key(decision("mulligan", {}, context={"mulligansSoFar": 1}, seat=1)), "m1.1")


class AnswerPayloadTest(unittest.TestCase):
    def meta(self, kind, context=None, hand=None):
        return {"kind": kind, "context": context or {}, "hand": hand or []}

    def test_conversions(self):
        ap = pilot.answer_payload
        self.assertEqual(ap(self.meta("mulligan"), {"action": "keep"}), "keep")
        self.assertEqual(ap(self.meta("mulligan", {"mulligansSoFar": 1}, ["Forest", "Bear"]),
                            {"action": "KEEP", "bottom": ["Bear"]}), "keep|bottom=Bear")
        self.assertEqual(ap(self.meta("attack", {"canAttack": [3, 4]}),
                            {"attackers": [{"id": "#3", "target": "opponent"}, {"id": 4, "target": "#40"}]}),
                         "attack=3>opp;4>40")
        self.assertEqual(ap(self.meta("attack", {"canAttack": [3]}), {"attackers": []}), "attack=")
        self.assertEqual(ap(self.meta("block", {"attackers": [{"id": 9}]}),
                            {"blocks": [{"blocker": 5, "attacker": "#9"}]}), "block=5>9")
        self.assertEqual(ap(self.meta("counter", {"castableCounters": ["Negate"]}), {"action": "counter", "with": "Negate"}),
                         "counter=Negate")
        self.assertEqual(ap(self.meta("main"), {"land": None, "cast": [
            {"card": "Shock", "timing": "before combat", "target": "#9"}, {"card": "Opt", "timing": "after", "target": None}]}),
            "land=-|cast=Shock@before@9;Opt@after@")
        self.assertEqual(ap(self.meta("main"), {"land": "Forest", "cast": []}), "land=Forest|cast=")
        self.assertEqual(ap(self.meta("endstep"), {"cast": [{"card": "Opt", "target": "me"}]}), "cast=Opt@@me")

    def test_rejections(self):
        ap = pilot.answer_payload
        bad = [
            (self.meta("mulligan", {"mulligansSoFar": 1}, ["Forest"]), {"action": "keep"}),
            (self.meta("mulligan", {"mulligansSoFar": 1}, ["Forest"]), {"action": "keep", "bottom": ["Island"]}),
            (self.meta("mulligan"), {"action": "maybe"}),
            (self.meta("attack", {"canAttack": [3]}), {"attackers": [{"id": 5}]}),
            (self.meta("block", {"attackers": [{"id": 9}]}), {"blocks": [{"blocker": 5, "attacker": 8}]}),
            (self.meta("counter", {"castableCounters": ["Negate"]}), {"action": "counter", "with": "Cancel"}),
            (self.meta("main"), {"cast": [{"card": "Shock", "timing": "later"}]}),
            (self.meta("main"), {"cast": [{"card": "A;B", "timing": "before"}]}),
            (self.meta("endstep"), {"cast": [{"card": "Opt", "target": "the bear"}]}),
            (self.meta("main"), "cast Shock"),
        ]
        for meta, ans in bad:
            with self.assertRaises(pilot.PayloadError, msg=(meta, ans)):
                ap(meta, ans)

    def test_unnamed_targets(self):
        text = "hand (2): Elusive Otter, Wild Ride\n    #79 Gene Pollinator 1/2"
        def target(t):
            ans = {"cast": [{"card": "Wild Ride", "timing": "before", "target": t}]}
            return pilot.unnamed_targets(ans, text)["cast"][0]["target"]
        self.assertIsNone(target("Elusive Otter"))  # no id to give: Forge chooses
        self.assertEqual(target("Gene Pollinator"), "Gene Pollinator")  # has an id: still rejected
        self.assertEqual(target("the bear"), "the bear")  # not in the case
        self.assertEqual(target("#79"), "#79")

    def test_answer_file(self):
        batch = {"batch": "batch-01", "cases": [
            {"case": "R001C001", "game": "a|b|0", "key": "n3", "hash": "h1", "kind": "attack", "seat": 0, "deck": "A",
             "context": {"canAttack": [3]}, "hand": []},
            {"case": "R001C002", "game": "a|b|1", "key": "m1.0", "hash": "h2", "kind": "mulligan", "seat": 1,
             "deck": "A", "context": {"mulligansSoFar": 0}, "hand": []}]}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "a.json"
            path.write_text('Here: [{"case": "R001C002", "answer": {"action": "mulligan"}, "reason": "r"},'
                            ' {"case": "R001C001", "answer": {"attackers": [{"id": 3}]}, "reason": "go"}]')
            rows = pilot.parse_answer_file(path, batch, "m")
            self.assertEqual([(r["game"], r["key"], r["payload"]) for r in rows],
                             [("a|b|0", "n3", "attack=3>opp"), ("a|b|1", "m1.0", "mulligan")])
            path.write_text('[{"case": "R001C001", "answer": {"attackers": []}}]')
            with self.assertRaises(ValueError):  # a case without an answer: the whole batch is asked again
                pilot.parse_answer_file(path, batch, "m")


class DecisionLogTest(unittest.TestCase):
    def test_answers_files_and_latest_wins(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            pilot.append_jsonl(run / "decisions.jsonl", [
                {"game": "g|h|0", "key": "n2", "hash": "a", "payload": "pass"},
                {"game": "g|h|0", "key": "m0.0", "hash": "b", "payload": "keep"}])
            with open(run / "decisions.jsonl", "a") as fh:
                fh.write('{"game": "g|h|0", "key": "n9", "hash"')  # cut short by an interruption: ignored
            pilot.append_jsonl(run / "decisions.jsonl", [{"game": "g|h|0", "key": "n2", "hash": "c", "payload": "forge"}])
            answers = pilot.answers_by_game(run)
            self.assertEqual(sorted(answers["g|h|0"]), ["m0.0", "n2"])
            self.assertEqual(answers["g|h|0"]["n2"]["payload"], "forge")
            path = run / "x.tsv"
            pilot.write_answers_file(path, answers["g|h|0"])
            self.assertEqual(path.read_text(), "m0.0\tb\tkeep\nn2\tc\tforge\n")
            with self.assertRaises(ValueError):
                pilot.write_answers_file(path, {"n1": {"hash": "x", "payload": "cast=A\tB@@"}})

    def test_summary(self):
        s = pilot.summarize({"decisions": [
            {"key": "n1", "kind": "main", "seat": 0, "close": True, "answered": True, "fallbacks": ["cast X: not in hand"]},
            {"key": "n2", "kind": "attack", "seat": 1, "close": False, "answered": False, "fallbacks": []}]}, {})
        self.assertEqual(s["seats"]["0"], {"decisions": 1, "close": 1, "answered": 1, "fallbacks": 1})
        self.assertEqual(s["fallbacks"][0]["reasons"], ["cast X: not in hand"])


class EnforcementCheckTest(unittest.TestCase):
    def test_carried_out(self):
        d = decision("main", {"cast": [{"name": "Shock", "phase": "MAIN1", "targets": []}], "lands": ["Forest"]})
        self.assertTrue(pilot.carried_out("main", "land=Forest|cast=Shock@before@", d)[0])
        self.assertFalse(pilot.carried_out("main", "land=Forest|cast=", d)[0])  # cast outside the plan
        self.assertFalse(pilot.carried_out("main", "land=Forest|cast=Shock@before@;Opt@after@", d)[0])
        self.assertTrue(pilot.carried_out("main", "land=Forest|cast=Shock@before@;Opt@during@", d)[0])
        self.assertTrue(pilot.carried_out("main", "land=Forest|cast=Shock@before@;Opt@after@", d, last_turn=True)[0])
        self.assertFalse(pilot.carried_out("main", "land=-|cast=Shock@before@", d)[0])
        a = decision("attack", {"attackers": [{"id": 3, "name": "X", "attacking": "opponent"}]})
        self.assertTrue(pilot.carried_out("attack", "attack=3>opp", a)[0])
        self.assertFalse(pilot.carried_out("attack", "attack=", a)[0])
        m = decision("mulligan", {"action": "keep", "bottom": ["B", "A"]})
        self.assertTrue(pilot.carried_out("mulligan", "keep|bottom=A;B", m)[0])


class AttributionTest(unittest.TestCase):
    def test_next_cut_skips_answers_equal_to_forges_choice(self):
        from tools.llm_pilot.attribute import next_cut
        a = [{"key": "n%d" % i, "hash": "h%d" % i} for i in range(5)]
        same = {r["key"]: r["hash"] for r in a}
        self.assertEqual(next_cut(a, 0, same), 5)  # every later decision looks the same: only the last answer is left
        self.assertEqual(next_cut(a, 0, dict(same, n3="other")), 3)  # the third answer changed what the fourth saw
        self.assertEqual(next_cut(a, 3, dict(same, n3="h3", n1="other")), 5)  # what came before the cut does not count
        self.assertEqual(next_cut(a, 4, {}), 5)
        self.assertIsNone(next_cut(a, 5, {}))

    def test_write_cut_leaves_the_rest_to_forge(self):
        from tools.llm_pilot.attribute import write_cut
        a = [{"key": "n2", "hash": "h2", "payload": "pass"}, {"key": "n5", "hash": "h5", "payload": "pass"}]
        with tempfile.TemporaryDirectory() as d:
            write_cut(Path(d) / "a.tsv", a, 1)
            rows = dict(l.split("\t", 1) for l in (Path(d) / "a.tsv").read_text().splitlines())
        self.assertEqual(rows["n2"], "h2\tpass")
        self.assertEqual(rows["n5"], "*\tforge")
        self.assertEqual(rows["m1.0"], "*\tforge")


class JobLineTest(unittest.TestCase):
    def test_pilot_fields(self):
        job = Job(id="x", seed=1, decks=["a.dck", "b.dck"])
        self.assertNotIn("decide=", job.line())
        job = Job(id="x", seed=1, decks=["a.dck", "b.dck"], decide="0,1:main", answers_path="/r/a.tsv", dry=True)
        self.assertTrue(job.line().endswith("decide=0,1:main\tanswers=/r/a.tsv\tdry=1"))
        with self.assertRaises(ValueError):
            Job(id="x", seed=1, decks=["a"], answers_path="/r/a.tsv").line()


class CaseRenderingTest(unittest.TestCase):
    def test_answer_format_replaces_free_text(self):
        state = {"turn": 3, "phase": "COMBAT_DECLARE_ATTACKERS", "activePlayer": "you", "stack": [],
                 "you": {"life": 20, "hand": [], "handCount": 0, "library": 50, "landsPlayedThisTurn": 1, "manaOpen": 0,
                         "battlefield": [{"id": 3, "name": "Bear", "types": "Creature - Bear", "tapped": False,
                                          "power": 2, "toughness": 2}], "graveyard": [], "exile": []},
                 "opponent": {"life": 20, "handCount": 7, "library": 50, "landsPlayedThisTurn": 0, "manaOpen": 0,
                              "battlefield": [], "graveyard": [], "exile": []}}
        case = {"decision": {"kind": "attack", "seat": 0, "deck": "A", "opponentDeck": "B", "state": state,
                             "context": {"canAttack": [3]}},
                "head": {"first": 0, "seats": [{"deck": "A", "main": {"Bear": 60}}, {"deck": "B", "main": {"Bear": 60}}]}}
        text = pilot.render_case("R001C001", case)
        self.assertNotIn("Answer as:", text)
        self.assertIn("ANSWER FORMAT: {\"attackers\"", text)
        self.assertIn("#3 Bear 2/2", text)
        json.dumps(text)


if __name__ == "__main__":
    unittest.main()
