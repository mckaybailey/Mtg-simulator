# Plan: Claude subagents make the hard decisions in real games (26 November 2026)

The decision probe (`probe/README.md`) showed Claude subagents choosing differently from Forge's AI
in about half of 198 logged decisions. Same-model judges preferred the subagents' choice in 88%
(78–93%) of the planning decks' decided cases. That figure is an upper bound, because the judges
share the answerer's model. The in-game step answers the question without a judge. The planning
decks play real games in which Claude makes the close decisions, and the result is a win rate.
This note is the plan for it. Stage G (the guides) is done and frozen; stage 0 is built and tested ("Stage 0 results"); stage 1 ran on 7 Dec ("Stage 1 results"); stage 2 finished on 26 Dec ("Stage 2 results"): Jund won 8.6 points less than with Forge on both seats. Stage 3 is not started.

**Decided by the user (26 Nov).** The decks are Jund Sacrifice, then Dimir Uldaros. Stage 2 uses
about 500 games a deck: 30 per pairing against the 17 others, 510 games. The user will not grade
probe cases (probe option 1 is skipped). **Both seats are Claude with a guide:** the tested deck
and its opponent are each piloted by Claude, each with a researched guide for its own deck. So the
guides are written for all eighteen meta decks, every deck the tested decks meet (see "Stage G"
below).

## The question and the gate

**Question.** When both players' close decisions are made by Claude with a guide to their own
deck, does an underrated planning deck's win rate move toward its real one? Forge's AI still
makes every other decision of both seats. Piloting both seats the same way keeps the comparison
symmetric. A deck that gains only because its opponent is still Forge would not say much about
the calibration, whose real rates come from people on both sides.

**Gate.** An A/B difference against the same games played by Forge on both seats, with an
interval that excludes zero. The size matters as much as the sign. Jund Sacrifice wins 38.0% on the Swiss line
against a real 57.6%, so a gain of 5 points would not change the calibration's picture. A gain of
15 or more would.

## Which decisions go to Claude

These are measured on the 420 logged games of step B (`runs/probe-b3`, the planning decks against
the creature decks). A planning seat meets 24.3 decisions a game, and 19.9 of them pass the probe's
"close spot" filter (`tools/probe/make_cases.py`, `close_spot`). The median is 17.5 and the 90th
percentile 35.

| Kind | Close spots per planning seat-game | Step D grade (answerer's share of decided) | Version 1 |
|---|---|---|---|
| main (the turn plan from main phase 1 to cleanup) | 4.72 | 88% (73–95%) | yes |
| attack | 2.05 | 100% (65–100%) | yes |
| block | 0.92 | 100% (74–100%) | yes |
| endstep (instant on the opponent's end step, or hold) | 0.89 | 86% (49–97%) | yes |
| counter | 0.85 | 75% (30–95%) | yes |
| mulligan | 0.83 | 86% (49–97%) | yes |
| main2 | 4.51 | 62% (31–86%) | no: the turn plan already covers it |
| upkeep, draw | 5.18 | 2 cases | no: Forge decides, as today |

Version 1 hands over about **10.3 decisions per planning seat-game**. The opponent's seat gets the
same kinds under the same filter. Its count is not measured yet (stage 1 measures it), so the
estimate below assumes about **20 Claude decisions per game** over both seats. Forge still makes
every other choice on both seats: targets the plan does not name, the order of casting, triggers,
mana payment, and modes.

## How the game waits for an answer: replay to the next open decision

A Java game cannot keep running while a subagent thinks for minutes, and a JVM left blocked is
lost when the container restarts. The design uses the fact that a seed replays a game exactly
(4,588 of 4,590 games in the calibration replay):

1. The driver plays the game from its seed. At each Claude decision it looks up the answer in the
   run's decision log, keyed by game id and decision number.
2. At the first decision with no answer, the driver stops the game. It writes the case, which is the
   snapshot already taken at that moment, plus a state hash. The game's status is `pending`.
3. The orchestrator (the main session) gathers every pending case of the round. It turns them into
   case text with the probe's renderer (`make_cases.case_text`, so the answerers see what the
   probe's answerers saw) and hands them out in batches of about 10 to fresh subagents. Each
   batch's cases come from different games.
4. The answers are parsed into the driver's answer format and appended to `decisions.jsonl`. Then
   every pending game is replayed from its seed. It runs identically up to the answered decision,
   applies the answer, and goes on to its next open decision.
5. The round ends when no game is pending.

This gives reproducibility for free. `decisions.jsonl` plus the seed replays every game, and
resuming (`collect`, then `round`) works. A restart loses at most the round in flight. The state hash catches a game that
does not replay. Such a game is dropped and counted, never patched. A game needs as many rounds as
it has Claude decisions over both seats, an estimated 20 at the median and 35 or more at the 90th
percentile. Replays cost engine time, an estimated 5–6 hours for a 510-game stage on 4 cores. That runs while the next round's subagents think.

## How the driver applies an answer

The answer kinds and formats are the probe's, so the parser in `tools/probe/collect.py` carries
over.

- **mulligan:** keep or mulligan, and the cards to put on the bottom.
- **attack:** the attackers and what each attacks. The set is checked against Forge's combat
  legality.
- **block:** blocker-to-attacker pairs, checked the same way.
- **counter:** counter with a named card, or pass. On "pass" the AI may not cast a counterspell at
  that spell.
- **main and endstep:** a whitelist. Forge's AI may cast only the cards the plan names (and play the
  named land) until the plan's window ends. It casts them in its own order and timing. A target the
  plan names by id is used when it is legal. Otherwise Forge picks.

An answer that cannot be carried out falls back to Forge's choice for that item. Examples are a
card that is not castable, as in the probe's C005 (Uldaros with 6 of 7 mana), or a target that is
gone. Every fallback is logged with its reason, and the fallback rate is reported next to the win
rate. Fallbacks replay too, because they are deterministic.

The driver work extends the snapshot code (`mtgsim/bridge/AGENTS.md`, "Decision snapshots"). It
adds a controller for each Claude seat that overrides `PlayerControllerAi`'s mulligan, attack and
block declarations and its choice of spell to play. Two new job fields go with it: `decide=` (the
seat and the kinds) and `answers=` (the log path). There is one new result status, `pending`.

## Stages

**Stage 0: build and prove it without Claude.** This has no subagent cost.
- The driver hook, the decision log, the orchestrator loop (`tools/llm_pilot/`), and unit tests of
  the parser and the log.
- **Replay test.** A decider that always returns Forge's own choice, played round by round through
  the full replay loop, must reproduce the baseline games bit for bit. It runs on the 180 games of
  three planning decks used for the snapshot checks.
- **Two Claude seats.** The decision log is keyed by game, seat and decision number. Each seat's case
  shows only that seat's view and its own deck's guide.
- **Enforcement test.** A decider that picks a different legal option, such as the second-best
  attacker set or a random legal block, must be carried out as given. A fallback is allowed only
  where the option really is illegal.

**Stage G: a guide for every meta deck, built now, alongside stage 0.** The probe's answerers saw
only the decklists and the cards' Oracle text, and many of the cards are newer than the model's
training. Real pilots know their deck's plan. Both seats are Claude, so every deck the tested
decks meet needs a guide. That means all eighteen meta decks in `decks/standard/meta/`. Each guide
is about one page, researched once from public primers, tournament reports and coverage, and
covers:
- the game plan and how the deck wins;
- key cards and interactions, and which cards to protect or hold;
- mulligan rules;
- how to play each meta matchup.

Rules:
- **One subagent per deck.** Each guide is written by its own subagent from public sources, then
  read by the main session for the rules below before it is committed.
- **Sources:** each claim cites its source. If the sites cannot be reached from the environment,
  the guide is written from the decklist and card text alone, and it says so.
- **Frozen:** the guides are committed as `probe/guides/<deck>.md` before the first pilot game, and
  none is edited during a stage. Every case of a deck gets the same text, so games replay.
- **Written alike:** every guide uses the same headings, length and depth, so no deck gets a
  better-informed pilot than its opponent by accident.
- **General strategy only:** nothing from the simulated games and nothing about a particular game.
  The rule about hidden information still applies.
- **What it means for the result:** stage 2 measures "Claude with a guide on both seats" against
  "Forge on both seats". It does not separate the guide's share from Claude's. That would need an
  extra arm without guides, another 510 games. Run it only if the result is large enough to be
  worth splitting.

**Stage 1: a pilot of 30 games.** Jund Sacrifice, the most underrated deck at −19.6 on the Swiss
line, plays the six creature decks, 5 games each, seed 1, with Claude and a guide on both seats.
Jund has no counterspells, but several opponents in the full field do.
- **Measures:** decisions per game for each seat, subagent minutes per batch, the parse failure
  rate, the fallback rate, replay divergences and total wall time. The stage 2 estimates are
  redone from these.
- **Size:** about 600 decisions, or 60 subagent batches.
- **Purpose:** it checks the mechanics, not the effect. 30 games cannot show a difference.

**Stage 2: the A/B.** Jund Sacrifice against all 17 other meta decks, 30 games per pairing, seed 1:
510 games, with Claude and a guide on both seats.
- **Baseline arm:** the same games played by Forge on both seats. Those are the 510 Jund games of the calibration
  run `runs/rr18-cal`, so they need no new games if the job ids and seeds match.
  Stage 0 checks that they do.
- **Size:** about 10,000 decisions (estimated, both seats), or about 1,000 subagent batches.
- **Precision:** each arm is about ±4.3 points. The difference is about ±6 points, because the games
  share seeds but diverge after the first changed decision.
- **What it shows:** a gain of 6 or more counts as a reliable gain, and 15 or more is clear.

**Stage 3: only if stage 2 shows a reliable gain.** (It did not: see "Stage 2 results". Not started.)
- Dimir Uldaros (−17.7, holds counterspells), the same way. Its guide and its opponents' guides
  already exist from stage G.
- Put the two decks' new pairing results into the Swiss calibration (`calibrate`, as a new pairing
  table) and see whether the spread (11.4) and the rank correlation (0.11) move beyond noise. That
  is the project's metric.
- After that, decide whether the other planning decks are worth the same treatment.

## Stage 0 design (worked out 26 Nov – 7 Dec 2026; built 7 Dec, see "Stage 0 results")

What the build session settled after reading the driver and Forge's AI. As built, two points differ:
mulligans after the first are decided in `tuckCardsViaMulligan` (this Forge bottoms the cards inside
`mulligan()`, before the next keep question), and answers that never come due are closed out with a
logged fallback. `mtgsim/bridge/AGENTS.md`, "LLM pilot", describes the code as it is.
Forge sources are in `~/.mtgsim/forge` (`forge-ai/src/main/java/forge/ai/`); the driver is
`mtgsim/bridge/ForgeBridge.java` (read `mtgsim/bridge/AGENTS.md` first).

**Job fields.** `decide=SEATS:KINDS` (for example `decide=0,1:mulligan,main,attack,block,counter,endstep`)
and `answers=PATH` (one file per game, written by the orchestrator). Without `decide=` nothing
changes: the job line, the controllers and every record stay as they are. New result statuses:
`pending` (stopped at an unanswered close decision) and `diverged` (an answered decision's state
hash did not match). The result gets a `pilot` object: `pending` (the case line, below), and
`decisions` (one entry per decision reached: key, kind, seat, close, answered, applied or the
fallback reasons).

**Controllers, without changing the random stream.** `createAi` returns Forge's `LobbyPlayerAi`,
whose `createIngamePlayer` makes a `PlayerControllerAi`. With `decide=` the driver uses its own
`PilotLobby extends LobbyPlayerAi` (same name, profile from `createAi`, avatar and sleeve 0, so
`GamePlayerUtil.createAiPlayer` draws no random numbers) whose `createIngamePlayer` makes a
`PilotController extends PlayerControllerAi` in the same place and order, then calls
`getAi().setUseSimulation(null)` as Forge does. Both seats get one; a seat not in `decide=` passes
everything to `super`. `createMindSlaveController` stays a plain `PlayerControllerAi`. Do not swap
controllers after `createGame`: a second `AiController` would be built at a different time.
Monte Carlo settings (`applySeatMonteCarlo`, `applyFixedMonteCarlo`) still apply, since the
controller is a `PlayerControllerAi`.

**Decision points and keys.** With `decide=` the tracker's snapshots are always enabled
(`enableSnapshots`; they were shown not to change games), and the decider hooks `addSnap`:
`main`, `attack`, `block`, `endstep` and `counter` decisions are the tracker's own snapshots, keyed
`n<N>` by the snapshot's `n`, which is deterministic. **Mulligans are different:** the tracker only
adds mulligan snapshots at the first turn (`flushHands`), after the decisions, so the decider takes
them in `PilotController.mulliganKeepHand` from `stateJson(player)` and keys them
`m<seat>.<cardsToReturn>`; `onThePlay` is `firstPlayer == player`. Each key carries a hash
(SHA-256 of the decision line) so a replay that reached a different state stops as `diverged`.

**Close filter in Java.** Port `tools/probe/make_cases.py`'s `close_spot`, without its mulligan
clause that reads Forge's choice: mulligan = 2 or 5 lands in hand, or after a mulligan; main = turn
2 or later and at least two distinct non-land hand cards with mana value <= free mana (+1 if a land
can still be played); attack = two or more can attack, or the opponent has an untapped creature;
block = an untapped creature and (two or more of them, or two or more attackers); endstep and
counter = always (the snapshot already requires a castable card). Check it against the Python
function on the step B snapshots (`runs/probe-b3`, or `probe/run/probe-b3.tar.xz`) before relying on it.

**Pausing.** The tracker's handlers run inside Forge's event bus, which swallows exceptions, so a
handler cannot stop the game. At an unanswered close decision the decider records the case and
sets a stop flag; the next call to any overridden `PilotController` method (mulligan, attack,
block, `chooseSpellAbilityToPlay`) calls `game.setGameOver(GameEndReason.Draw)` and returns a
harmless default (keep, no attackers, pass). The case is the decision line in the snapshot format
plus the game head (`first`, both seats' decks and main lists), so `make_cases.case_text` renders
it unchanged.

**Applying answers** (each item that cannot be carried out falls back to Forge and is logged):
- *mulligan:* keep or mulligan; the bottom cards by name in `tuckCardsViaMulligan`.
- *attack:* call `super.declareAttackers` first and keep its result if it equals the answer (so
  agreeing answers replay bit for bit); otherwise `removeFromCombat` Forge's attackers, add the
  answer's with `CombatUtil.canAttack(card, defender)`, check `CombatUtil.validateAttackers`, and
  restore Forge's set if it fails.
- *block:* the same with `combat.undoBlockingAssignment`, `combat.addBlocker`,
  `CombatUtil.canBlock(attacker, blocker, combat)` and `CombatUtil.validateBlocks(combat, player)`.
- *main and endstep:* a whitelist of spells (by name and count) for spells cast with an empty
  stack in the window (main: own turn, first main phase to cleanup; endstep: that end step);
  responses with something on the stack stay Forge's. When `super.chooseSpellAbilityToPlay`
  returns a spell not on the list, choose again with Forge's own ranking on the allowed list:
  `AiController.chooseSpellAbilityToPlayFromList(list, true)` (private; call by reflection) over
  `ComputerUtilAbility.getSpellAbilities(ComputerUtilAbility.getAvailableCards(game, player), player)`
  minus land abilities and disallowed spells; else pass. **Do not use `SpellAbility.setSkip`:**
  `getSpellAbilityToPlay` un-skips its previous skip list on every call, which loops. Forcing: when
  the AI passes with an empty stack, cast a remaining "before combat" item in the first main phase,
  and remaining "after combat" and "before combat" items in the second; "during combat" items are
  allowed but never forced. To force: the hand card by name, its spell abilities from
  `getAllPossibleAbilities(player, true)`, the answer's target if `sa.canTarget(it)` else
  `getAi().doTrigger(sa, true)` to pick legal targets, then `ComputerUtilCost.canPayCost(sa, player,
  false)`; each item is tried once. The named land replaces the AI's land choice (or is played when
  the AI passes in the first main phase); "none" blocks land plays. Items are counted off on the
  tracker's cast and land events.
- *counter:* "pass" disallows `Counter` spells aimed at that spell (choose again as above);
  "counter with X" forces X at it (top-level `Counter` API only; charms fall back).

**Answer format.** Subagents answer in a strict JSON line per case (not the probe's free text, whose
parser needed many fixes); the orchestrator turns it into the driver's per-game answers file, one
line per key: `KEY<TAB>HASH<TAB>PAYLOAD`. Payloads: `keep` / `keep|bottom=A;B` / `mulligan`;
`attack=ID>opp;ID>PLANESWALKER_ID` (empty: no attack); `block=BLOCKER>ATTACKER;...`; `pass` /
`counter=NAME`; `land=NAME|cast=NAME@before|during|after@TARGET;...` (no `land=`: Forge chooses;
`land=-`: none); `cast=NAME@@TARGET;...` for endstep. Targets are card ids, `opp` or `me`. Card
names contain no `|`, `;`, `@` or tabs.

**Orchestrator (`tools/llm_pilot/`).** Plans the stage's games with the same ids and seeds as the
`matrix` run (`experiment.game_seed`), so the baseline arm is `runs/rr18-cal`'s games. Each round:
run every unfinished game with its answers file; gather `pending` cases; render each with
`make_cases.case_text`, the deciding deck's guide (`probe/guides/<deck>.md`) and the answer format;
hand out batches of about 10 cases from different games to fresh subagents; parse; append whole
batches to `decisions.jsonl`; commit and push. `collect` then `round` (no `--resume` flag) rebuilds everything from the
folder. It follows the usage-limit rule in `AGENTS.md` ("LLM pilot runs"): on a usage-limit error
it stops, commits, prints the reset time and the resume command, and the session schedules a
resume message.

**Tests, in order.** Unit tests (payload grammar, answers file, log, close filter, all without
Forge); the close-filter cross-check against Python; the **replay test** (answers built from Forge's
own choices in a snapshot run must reproduce its games bit for bit; the snapshot `n` is the same
key). Use step B's run, `runs/probe-b3` (420 games, seed 1, the planning decks' gauntlets against the
creature decks), which is committed packed in `probe/run/probe-b3.tar.xz`, so it survives a new
container; `runs/snap3-*` (30-game matches of three planning decks) may be gone. Re-run step B
from `probe/run/probe-b3.sh` if the driver changed in a way that alters snapshots; the **enforcement test** (a different legal answer, such
as another attacker set or a random legal block, is carried out as given, with fallbacks only where
the option is illegal); and a check that `runs/rr18-cal`'s Jund games have the stage's ids and seeds.

## Stage 0 results (7 Dec 2026)

Built: the driver hook (`mtgsim/bridge/ForgeBridge.java`, `decide=` / `answers=` / `dry=`), the
orchestrator `tools/llm_pilot/pilot.py` (plan, round, prompt, collect, status, compare,
enforcement), the cross-check `tools/llm_pilot/crosscheck.py` and unit tests
(`tests/test_llm_pilot.py`). No subagent time was spent: the subagent path (batch files, prompt,
collect, a malformed batch listed to ask again, the answer applied in the next round) was tested
with hand-written answer files.

- **Baseline ids and seeds.** `plan --baseline runs/rr18-cal --deck jund-sacrifice` recomputes all
  510 seeds from the decks and seed 1, and `plan --meta decks/standard/meta -n 30` gives the same
  ids, seeds, seats, deck files and AI profiles. Stage 2's Forge arm needs no new games.
- **Hook changes nothing by itself.** Dry mode on all 420 games of step B: 419 records and snapshot
  files identical byte for byte (the other game does not replay on any driver).
- **Close filter.** Agrees with the probe's `close_spot` on all 12,410 decisions of those games
  (mulligan 1,074, main 6,632, attack 2,935, block 900, endstep 510, counter 359).
  **Close decisions per game, both seats: mean 19.7, median 17, 90th percentile 31.**
- **Replay test.** The 60 Jund games of step B, played round by round through the full loop with
  Forge's choice as every answer: 60 of 60 identical to the baseline, 1,252 answers, no fallback.
  20.9 close decisions per game (28.9 decisions in all). The loop took 58 rounds: a round answers one
  decision per unfinished game, so **the number of rounds is the longest game's close-decision
  count, not the number of batches**. About 55 minutes of engine time on 2–4 workers, without
  subagents. All answers at once (crosscheck `--replay`, 419 games): 417 identical; 2 stop as
  `diverged`, probably a spell Forge tried and did not cast, whose refusal changes the random
  stream. That is a limit of replaying Forge's own games with answers (about 0.5%); a pilot game's
  answers are hashed against its own states, so pilot games replay.
- **Enforcement test.** 12 games each of Dimir Uldaros and Jund Sacrifice against creature decks,
  with a different legal-looking choice as every answer (random attack and block sets, random keeps,
  mulligans and bottom cards, random sets of the spells in hand whose mana value fits, a random
  land or none): every attack (156), mulligan (31) and counter answer (3) was
  carried out as given, and every block, main and endstep answer either as given (43, 145, 8) or with
  a logged fallback. The fallbacks are the test answers' own mistakes: "cannot pay the cost" (210),
  "no legal targets" (30), blocks an evasive attacker forbids. One block answer was neither (a
  Spirit token no creature could block, so Forge never asked); the driver now logs answers that never
  came due, and that game logs it.

## Stage 1 results (7 Dec 2026)

Run folder `pilot/stage1` (committed after every round): Jund Sacrifice against the six creature
decks, 5 games each, seed 1, the games of `runs/rr18-cal`, Claude with its deck's frozen guide on
both seats, decide `mulligan,main,attack,block,counter,endstep`. **The mechanics work; the result
says nothing about strength** (30 games).

- **Games:** 30 of 30 finished `ok`, **0 diverged**, no timeout or error. Mean 12.4 turns.
- **Jund's record (mechanics check only):** 7–23 (23%); Forge on both seats won 9 of the same 30
  seeds. By opponent: Boros Dwarves 2–3, Boros Dragons 2–3, Mono-Black Aggro 2–3, Orzhov Lifegain
  1–4, Mono-Green Landfall 0–5, Rakdos Lizards 0–5. With 30 games each rate is about ±15 points;
  the difference from Forge's 9 is noise.
- **Decisions per game:** 27.0 in all, **18.4 close** (all answered by Claude), median 17.5,
  range 11–26. Per seat: Jund 14.0 decisions, 9.6 close; the creature deck 13.0, 8.8 close. Stage 0's
  estimate from Forge's own games was 19.7–20.9.
- **Answers:** 552 decisions in **160 batches** over **26 rounds** (the longest game had 26 close
  decisions). Batches are grouped by deck, so a round of 30 games gave 7–8 batches of 1–10 cases
  (3.5 cases a batch on average), not 10-case batches: the estimate of about 60 batches assumed full ones.
- **Subagent time:** each batch is one fresh subagent reading its batch file (guide, card
  reference, cases) and writing the answers: about 80–115k tokens and 7–45 s each, Jund's
  10-case batches up to about 2 minutes. All of a round's batches ran at once; the answer phase of a
  round took 13–213 s (mean 75 s), set by the slowest batch.
- **Parse failures:** 1 of 160 batches (round 8, a Jund batch of 10 that left out one case). It was
  asked again whole and parsed. No usage-limit error.
- **Fallbacks:** 54 of 552 answers (9.8%), 1.8 per game; Jund 1.2 per game, the creature decks 0.6.
  By kind and reason: main "cannot pay the cost" 44 (Jund 28, opponents 16: the plan named more
  spells than the mana allowed, so Forge cast what fit); block, not asked because no creature could
  block 5; main, never due because the game ended 4; block, a pair that was not possible 3; block,
  not a legal declaration 2; main, an illegal target 2; main, a land that could not be played 1;
  main, a card no longer in hand 1. Each is logged in the game's `pilot.fallbacks` (games.jsonl).
- **Wall time:** 52 minutes from round 1 to the end: 33 minutes of answer phases, 20 of collect,
  commit and replay (20–62 s a round, replay of 30 games on 4 workers).

**Stage 2 estimate, redone from these numbers.** 510 games, about 18.4 close decisions each:
**about 9,400 decisions**. Rounds: the longest game, about 30–35 for 510 games (26 here). Each
round groups one case per pending game by deck: early rounds have about 510 Jund cases and 30 per
opponent, so **about 100 batches a round** (51 Jund, 3 for each of the 17 opponents) and **about
1,000 batches in all** at up to 10 cases a batch, about 85–100M subagent tokens (stage 1: 160 batches,
about 14M). Replay: about 1.2 s per pending game per round on 4 workers, so about 10 minutes for
the first rounds, 3–4 hours over the stage. Answers: about 1,000 batches at 40–120 s each, about 15–25
hours of subagent time, which is 2–3 hours of wall time at 10 batches at once. **Total: about
6 hours of wall time without pauses, over several sittings.** At about 7 times stage 1's token use,
stage 2 is likely to hit the plan's usage limit more than once; the resume rule in `AGENTS.md`
covers that. The main session also starts each subagent itself, about 1,000 launches, so expect
several context compactions; the run folder carries the state through them.

## Stage 2 results (finished 26 Dec 2026)

`pilot/stage2`: Jund Sacrifice against all 17 other meta decks, 30 games each, seed 1, Claude with a
guide on both seats. All 510 games finished and none diverged. The Forge-only arm (`forge.jsonl`,
same games and seeds) equals the stored calibration run in 17 of 17 pairings.

**Jund got worse, not better.** Its real win rate is about 57.6%.

| Both seats piloted by | Jund's wins | Win rate (95%) |
|---|---|---|
| Forge | 196 of 510 | 38.4% (34.3–42.7) |
| Claude (close decisions) | 152 of 510 | 29.8% (26.0–33.9) |
| Paired difference | 56 won only with Claude, 100 only with Forge | **−8.6 points (−13.1 to −4.1)** |

| Opponent | Forge wins | Claude wins | | Opponent | Forge wins | Claude wins |
|---|---|---|---|---|---|---|
| Azorius Artifacts | 15 | 9 | | Golgari Midrange | 10 | 6 |
| Azorius Control | 17 | 11 | | Grixis Reanimator | 16 | 19 |
| Azorius Momo | 14 | 6 | | Izzet Prowess | 17 | 13 |
| Boros Dragons | 8 | 2 | | Izzet Spellementals | 9 | 10 |
| Boros Dwarves | 7 | 6 | | Mono-Black Aggro | 8 | 6 |
| Dimir Excruciator | 17 | 15 | | Mono-Green Landfall | 3 | 3 |
| Dimir Midrange | 13 | 11 | | Orzhov Lifegain | 9 | 2 |
| Dimir Uldaros | 17 | 16 | | Rakdos Lizards | 5 | 8 |
| Four-Color Control | 11 | 9 | | | | |

Wins are out of 30, so a single pairing's difference is mostly noise.

- **Volume:** 57 rounds, 1,273 batches, 9,532 decisions (28.7 per game, 18.7 of them close). About 11%
  of the answers had a part that could not be carried out and fell back to Forge.
- **Two things changed during the run.** Two successive model versions answered (rounds 1–4 and most
  of round 5 the older one, everything after it the newer; the `model` field of `decisions.jsonl`
  says which). From round 7 the collector reads a target given by name, where the case shows the card
  without an id, as "Forge chooses" instead of rejecting the batch.

### Why Jund lost ground

**Claude helped Jund's opponents more than it helped Jund.** `attribute.py` replayed every game with
only its first k answers and Forge for the rest, for every k that changed something (5,580 answers,
5,894 replays, 0 mismatches; `attribution.jsonl`). The changes of winner add up to the −44 wins:

| Whose answers | Changed the game | Jund's wins gained | lost | Net (95%) |
|---|---|---|---|---|
| Jund's | 3,007 | 238 | 210 | +28 (−6 to +63) |
| The opponent's | 2,573 | 175 | 247 | **−72 (−104 to −40)** |
| of which its main-phase plans | 1,767 | 129 | 176 | −47 (−77 to −15) |

- **The opponents' gain is in the non-creature decks.** Against the eleven of them, Jund's answers
  net +36 wins (+5 to +67) and the opponents' −67 (−96 to −39), over 330 games. The largest opponent
  gains are Azorius Artifacts and Azorius Control (−14 each), Izzet Spellementals and Dimir Uldaros
  (−10 each).
- **Against the six overrated creature decks nobody's answers clearly helped:** Jund's −8 (−22 to +7),
  the opponents' −5 (−20 to +10), over 180 games. This is where Jund most needed a gain to approach
  its real rate, and better close decisions did not supply one.
- **No single habit explains it.** Split by kind and by type of difference (more or fewer attackers,
  more or fewer spells, other land, keep or mulligan), no part of Jund's play is a clear loss.
  Its weakest part is mulligans, −6 (−17 to +4).

**A pilot fault was found, but it is not the cause.** Forge decides on its own whether to pay 2 life
for a shock land, without looking at the plan. When Jund's plan needed that land's mana, the plan
failed 249 of 291 times (86%), against 4% with other lands. The opponents' failed 66 of 98 times.
`land_cost.py` replayed all 467 affected plans with and without the life paid, Forge playing on from
there: 310 then went through, and Jund's wins changed by +3 (−13 to +20) for its own plans and −8
(−16 to 0) for the opponents', −5 together (−24 to +14). The driver now has the fix as an option
(`payland=`), off by default so stage 2 still replays; use it in any later stage.

**How far to trust this.** The −8.6 points and the opponents' share are beyond noise. The splits by
deck group were chosen after seeing the data. Each answer's effect is one continuation played by
Forge, so only sums mean something, and they depend on the order (each answer is judged on top of the
earlier ones). The 86% counts plans that needed the new land by mana value, not by colour.

**What it means for the plan.** Stage 3's condition, a reliable gain, was not met. A deck's win rate
with Claude on both seats measures whether that deck gains *more* than its opponents. Raising one
underrated deck this way is therefore not a route to the real ranking by itself. Because the
opponents also changed, a Dimir Uldaros stage would answer a different question than "does Claude pilot
it better". Letting Claude play only the tested deck's seat would answer that one, but not calibration.

## Cost, time and limits

- **Subagent volume:** stage G is 18 guide subagents. Stage 1 is about 60 batches, stage 2 about
  1,000, and stage 3 about 1,000 per deck, all estimated with both seats on Claude. The minutes per
  batch are unknown until stage 1 measures them. At an assumed 3–6 minutes and 10 at once, stage 2
  takes 5–10 hours of subagent time. Replays overlap it, at an estimated 5–6 hours of engine time.
  A stage then runs over more than one sitting, resuming from the committed log. All of it runs
  against the session's plan, not an API key. The model is the session's (no override), and each
  answer logs which model gave it.
- **The session must stay open while a stage runs.** The orchestrator is the main session, and the
  container stops about 10 minutes after the session goes idle. Every round's state is on disk.
  `decisions.jsonl` is committed after every few rounds, so a new container can resume the stage
  from the log.
- **Hidden information.** A case shows only what the deciding seat could know. This is the probe's
  rule and the probe's renderer, already audited.
- **What a gain would and would not mean.** Claude makes only about 10 decisions per seat per game,
  and Forge's heuristics make the hundred-plus others around them. If Jund moves toward its real
  rate with both seats on Claude, the close decisions were what separated the simulator from
  real play for this deck. If it does not, either they were not, or the rest of Forge's play still
  decides the game. A gain also does not make the simulator a cheap tool. Each Claude-piloted
  game costs minutes of subagent time, so this is a measurement, not a new default pilot.

## Decisions

Made by the user on 26 Nov: the decks are Jund Sacrifice, then Dimir Uldaros; stage 2 uses 510 games
a deck; probe option 1 is skipped; both seats are Claude with a guide to its own deck; and guides
are written now for all eighteen meta decks (stage G). Azorius Control was not
chosen: it has the most counter and hold decisions, but it is already within 3 points of its real
rate.
