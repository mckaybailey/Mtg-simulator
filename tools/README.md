# Analysis scripts

Small standard-library scripts used to produce the numbers in `VALIDATION.md` and
`decks/standard/meta/README.md`. Run them from the repository root on run directories made by
`python3 -m mtgsim` (they read `summary.json`, `games.jsonl` and `decks/standard/meta/gauntlet.json`).
They are not part of the package and have no tests of their own; `mtgsim/tune.py` has the tested
implementation of the same metrics.

| Script | What it prints |
|---|---|
| `calibration.py RUN_DIR [--game1] [--only SLUGS] [--reps N]` | each deck's simulated vs real win rate for a `matrix` run, plain and weighted by the opponents' `meta_share`; Spearman and Pearson correlation, mean absolute gap and spread (SD) for both weightings, each with a game-noise range (parametric bootstrap: every pairing's wins redrawn from its observed rate). `--game1` reads a best-of-three run's game 1s (`pairings_game1`) instead of its matches; `--only` keeps the listed decks and the pairings among them. Writes `RUN_DIR/calibration*.json` |
| `calibration_diff.py RUN_A RUN_B [--only SLUGS] [--reps N]` | the same metrics for two `matrix` runs and B minus A with a 95% bootstrap interval (both sides resampled independently), over the decks both have. `RUN#game1` reads that run's game 1s, so `RUN#game1 RUN` compares one best-of-three run's best-of-one games with its matches |
| `field_calibration.py MATRIX_RUN[#game1] GAUNTLET_RUN... [--only SLUGS]` | the meta decks' win rates against the whole field: the matrix run's meta-vs-meta games plus gauntlet runs of meta decks against outside decks (`decks/standard/fracture-2026-field/`), each opponent weighted by its `meta_share`; real vs simulated per deck, Spearman, mean gap and SD with and without the field, with game-noise ranges. A folder of gauntlet runs counts as all of them |
| `field_runs.sh` | plays each meta deck against `decks/standard/fracture-2026-field/` (best-of-one, 30 games, seed 1) into `runs/field/<deck>`; skips finished decks and resumes a half-done one, so run it again after a restart |
| `compare_arms.py HERO RUN_DIR... [--cards "A,B"]` | one deck's gauntlet runs on different engines (same seeds): win rate and interval per run, per-opponent rates, how often the named cards were seen and cast, and each later run minus the first, unpaired and paired over shared game ids |
| `matchup_check.py RUN_DIR MATCHUPS_JSON` | a `matrix` run's pairing win rates against `decks/standard/meta/real-matchups-unverified.json` (unambiguous rows only, pooled per pairing) |
| `compare_games.py RUN_A RUN_B [RUN_C RUN_D ...]` | game-by-game comparison of runs that should be identical (same seeds): status, winner, turns, first seat, seats, seed, and each player's opening hand, draws, plays, mulligans, turns, life and loss reason |
| `mc_cost.py RUN_DIR [RUN_DIR ...]` | what Monte Carlo search cost in a run: engine time per game, rollouts and decisions per game (the `mc` counters in `games.jsonl`), and from the worker logs the search time per rollout and the decisions by kind |
| `sample_runs.sh` | plays each meta deck against the 100-list field sample `decks/standard/fracture-2026-sample/` (best-of-three, Forge sideboarding, `N` matches per pairing, default 6, seed 1) into `runs/sample/<deck>`; skips finished decks and resumes a half-done one |
| `sample_calibration.py MATRIX_RUN[#game1] SAMPLE_RUNS [--reps N]` | the meta decks' win rates against the sample (every list once, and with same-`archetype` lists left out) next to their share-weighted rates against the other meta decks in MATRIX_RUN; Spearman, mean gap and SD with game-noise ranges, and sample minus meta-only with a 95% range. Writes `SAMPLE_RUNS/sample_calibration.json` |
| `field_bound.py RUN_DIR [GAUNTLET_JSON]` | for a `matrix` run of meta decks: the spread (SD) and mean gap against real win rates with equal and meta-share-weighted opponents, and with an added outside field beaten 50% of the time by every deck; per deck, the win rate it would need against the outside field to match its real one (outside 0–100: no field can) |
| `swiss_check.py RUN_DIR\|TABLE.json [GAUNTLET_JSON] [--events real\|N:R[:cR/L][:wW][:lL],...] [--other-rate X] [--games] [--no-other]` | whether Swiss pairing would pull a `matrix` run's meta win rates towards the real ones: converts each pairing's game rate to a best-of-three match rate, plays simulated Swiss events (decks drawn by `meta_share`, the rest of the field as "other" at 50%, paired by record, no rematches, mirrors and byes left out of the rates) and prints per deck and as SD, mean gap, Spearman and sign errors the round-robin game rates, the round-robin match rates and the Swiss rates, with the Swiss-minus-round-robin difference and a game-noise range. `--events real` is the structure of the three events behind the real win rates; `decks/standard/meta/sim-matchups.json` is the calibration's pairing table, so no run folder is needed. The field and the events are `mtgsim/calibration.py`'s, the code behind `python3 -m mtgsim calibrate` (the reference metric); this script keeps the research options (`--cut`, `--drop`, `--games`, `--no-other`, `--other-rate`) |
| `update_calibration.py RUN_DIR [GAUNTLET_JSON]` | writes `sim_win_rate` (round robin), `sim_swiss_win_rate` (the run's Swiss calibration line; `calibrate RUN_DIR` adds it to older runs) and `ai_pilot` (from the Swiss gap) into a `gauntlet.json` from a `matrix` run and prints the README table (edit the `calibration` string by hand) |

| `probe/make_cases.py RUN_DIR... [--out probe] [--n 200] [--seed 1]` | decision probe step C: samples close decisions from a `--snapshots` run, stratified by deck and decision kind, and writes them as plain-text cases in batches with the Oracle text of every card named, plus a separate key with Forge's choices (`probe/README.md`); `--same-as KEY --old-run RUN` rebuilds an earlier round's decisions from a replay of the same games instead of sampling |
| `probe/collect.py [--out probe]` | merges the blind answers (`probe/answers.jsonl`) with the key and prints how often they agree with Forge, by group and decision kind, with Wilson intervals; writes `probe/merged.jsonl`; spells an answer only holds are not counted as cast, and agreeing spell cases report whether the answer names Forge's targets |
| `probe/extract_answers.py --out DIR TRANSCRIPT...` | takes the answers from the answerers' subagent transcripts (prompt: `probe/answer_prompt.txt`), checks that each read only its own batch file, and writes `DIR/answers.jsonl` |

`VALIDATION.md` quotes noise ranges and intervals from 1,000 resamples (`--reps 1000`); fewer
resamples move the interval ends by a few hundredths.

## `llm_pilot/` (the in-game LLM pilot, `docs/llm-pilot-plan.md`)

`pilot.py` is the orchestrator; its docstring has the run folder's layout and every command. A stage
runs as rounds, from the main session:

A stage's run folder is `pilot/stageN` (committed after every round; `plan` writes a `.gitignore` for
what replays rebuild). The full stage 1 runbook is in `docs/ai-pilot-status.md`.

1. `pilot.py plan RUN --baseline runs/rr18-cal --deck jund-sacrifice --vs KEY... -n 5` (the
   baseline's games: same ids, seeds, seats, decks, AI profiles; the seeds are recomputed and
   checked), or `--meta decks/standard/meta --deck KEY -n 30` without the baseline run (the same
   games: checked 7 Dec against the 510 Jund games of `runs/rr18-cal`, ids, seeds, seats, deck files
   and AI profiles identical).
2. `pilot.py round RUN` replays every unfinished game with the answers so far (`decisions.jsonl`)
   and writes the round's pending cases as batch files grouped by deciding deck, about 10 cases from
   different games each, with that deck's guide (`probe/guides/`), the Oracle text of every card
   named, and each case rendered by the probe's `make_cases.case_text` with a JSON answer format.
3. Give each batch to a fresh subagent with `pilot.py prompt RUN BATCH` (from `answer_prompt.txt`);
   the subagent writes its answers to the batch's `.answers.json`.
4. `pilot.py collect RUN [--model NAME]` parses them; a batch is appended to `decisions.jsonl` only
   when every answer in it parses, otherwise it is listed to be asked again. Commit and push, then
   back to 2. On a usage-limit error follow `AGENTS.md`, "LLM pilot runs": stop, commit, schedule a
   resume, and resume with `round` (the run folder holds everything).

`pilot.py status RUN` prints progress, decisions per game and fallbacks. For the stage 0 tests,
`round RUN --oracle forge --loop` answers every case with the baseline game's own choice (the replay
test: `pilot.py compare RUN` then checks that every finished game equals the baseline's), and `--oracle alt` with another legal-looking
choice, after which `pilot.py enforcement RUN` checks every answer against what the game's snapshots
say happened. `crosscheck.py RUN_DIR... --out DIR` replays snapshot runs in dry mode and checks
records, snapshot files and the driver's close filter against `close_spot`. `payload.py` is the
answer grammar shared by all of them (unit tests in `tests/test_llm_pilot.py`).

For a finished stage (engine time only, no subagents): `ab.py forge RUN` plays the same games with
Forge alone into `RUN/forge.jsonl` and checks them against `sim-matchups.json`, and `ab.py report RUN
DECK` prints both arms and the paired difference. `attribute.py` replays each game with its first k
answers and Forge for the rest, for every k that changes something, so the difference splits into
decisions, seats and kinds (about 80 minutes for 510 games). `land_cost.py` measures the shock lands Forge
left tapped under the pilot's plans. During a stage, `step.sh` waits for a round's answers, collects,
commits, pushes and writes the next round; `drop_answer.py` and `merge_answers.py` re-ask single
cases. Two traps in replays: the game id is part of every decision hash, and decision keys count
snapshots, so keep the original job id and a `snap_path`.

## `log_analysis/`

Exploratory scripts that parse the per-game text logs of a run made with `--save-logs`; they
produced the blocking, removal and ward numbers in `VALIDATION.md` ("More card fixes, and why the
creature decks win"). Run from the repository root, with the run in `MTGSIM_RUN` (default
`runs/rr-patched`) and the folder on the path:
`MTGSIM_RUN=runs/x PYTHONPATH=tools/log_analysis python3 tools/log_analysis/combat.py`.
`parse.py` reads a log into turns and events and `board.py` keeps a rough board state on top of it
(it misses tokens until they act and ignores vigilance); the rest print one analysis each:
`basic` (records, play/draw, game length), `combat` and `blockavail` (attacks and blocks),
`lethal` (the turn before a kill), `removal DECK`, `remuse`, `remwr DECK` (removal aimed at a deck
and win rate by amount), `equip` (equipment, and when removal was cast), `ward` (spells lost to
Lavaspur Boots' ward). `activations.py DECK [--min N]` prints one deck's activated abilities per game and by phase, and its win rate and spells cast with and without each of its permanents on the battlefield (the Ba Sing Se method: a mana sink or a wrong-phase activation shows as fewer spells when the permanent is out); it found patches 0013 and 0014.  Deck names and several card lists are written for Boros Dwarves and Boros
Dragons; treat the output as a pointer to logs worth reading, not as exact counts.

`sideboard_plans.py [FOLDER] [--json OUT]` prints, for every pairing of a deck folder, the swaps Forge's
SideboardAdvisor makes (what games 2 and 3 of a `--bo3` run are played with); it uses the driver's
plan-only job and plays no games.
