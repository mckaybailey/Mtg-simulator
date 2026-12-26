# ForgeBridge.java

A small headless driver compiled against the Forge jar (`forge.ensure_bridge`) and cached in
`~/.mtgsim/bridge/<hash of jar fingerprint + this source>`, so editing this file triggers a
recompile on the next run. Forge is GPL-3.0 and this driver links against it.

## Protocol

- stdout carries only protocol lines; everything Forge prints is redirected to stderr (the
  runner saves it as `logs/worker-N.log` in the run directory).
- Startup: `{"type":"ready","forgeVersion":…,"java":…}` once the card database is loaded
  (several seconds), or `{"type":"fatal",…}`. With `-Dmtgsim.aiProfileDir=DIR` (always set by
  the runner: the run's `ai/` folder) the driver calls `AiProfileUtil.loadAllProfiles(DIR)` after
  `FModel.initialize`, replacing Forge's `res/ai` set, and the ready line adds `aiProfileDir` and
  `aiProfiles` (count). A profile setting this Forge does not know is a fatal startup error.
- stdin: one job per line, tab-separated `key=value`: `id`, `seed`, `timeout`, `format`,
  `mc` (`off|on|max|fixed|deep`, whole game), `log` (path or empty), repeated `deck=` (seat order),
  repeated `profile=`, repeated `seatmc=` (per seat; empty follows `mc`). `quit` ends the process.
  Any other Monte Carlo value makes the game an `error`. Three optional fields serve games 2 and 3
  of a best-of-three match (`experiment.plan_match_game`); without them the job is what it always
  was: `first=0` (seat 0 starts; any other value is an `error`), `sideboard=1` (both seats
  sideboard before the game, see below; needs exactly two decks), `planonly=1` (with
  `sideboard=1`: report the swaps and play nothing, status `plan`; used by
  `tools/sideboard_plans.py`).
  `snap=PATH` (optional, only sent with `--snapshots`) writes the game's decision snapshots to
  PATH, see below; without it no snapshot code runs.
  `decide=SEATS:KINDS`, `answers=PATH` and `dry=1` (optional, only sent by the LLM pilot,
  `tools/llm_pilot/`) hand a seat's close decisions to answers from a file, see "LLM pilot" below.
  Values may not contain tabs or newlines (`runner.Job.line` enforces it).
- One result line per job: `status` (`ok|timeout|error`), `winner` and `first` (seat index or
  -1), `turns`, `endReason`, `ms`, `restart`, and per player `mainCount`, `mulligans`, `turns`,
  `lossReason`, `altWin`, `life`, `opening` / `drawn` / `played` card-name counts, and the
  misplay fields below (all `null` when the game thread could not be stopped). Games in which a
  seat used Monte Carlo also carry `mc`: `decisions`, `rollouts` and `failures` (rollouts or
  decisions that ended in an exception) summed over both seats; games without it have no such
  key, so their records are byte-for-byte what they were before the field existed. Games with
  `sideboard=1` carry `sideboard`: per seat, the swaps made as `"out>in"` strings (one per copy;
  an empty list when the advisor changed nothing). The runner stores it in the record.

### Misplay fields (per player; read by `mtgsim/misplay.py`)

Card names are paper names, as in `played`. "Castable" below means: the player is the spell's
activating player as the engine last set it (spells it never set are skipped), the casting
restrictions other than timing pass (`checkActivatorRestrictions`, `checkZoneRestrictions`,
`checkOtherRestrictions`, can't-be-cast statics), every non-mana cost part can be paid, required
targets exist (a harmful effect, see `removal`, needs an opposing target even when its targets
are optional), it is not a second copy of a legendary card already on the player's battlefield,
and the player's untapped free mana sources can pay the printed mana cost with X = 1. Free
sources are permanents whose mana ability costs only a tap (no summoning sickness), sacrificing
itself, or life; each makes the colours its `Produced$` names (`Any`, `Chosen`, `Combo` → any
colour; `Amount$` when it is a number); coloured symbols are matched to distinct sources;
Phyrexian symbols are paid with life above 2; mana-pool mana is ignored. A
spree or tiered spell also needs one mode's additional cost (`ModeCost$`) on top of the printed
cost, for a mode whose required targets exist (since 24 Nov; before, Three Steps Ahead counted as
castable with one mana open). Since round 3 of the probe (24 Nov) the cost is changed as Forge
would change it on casting (`adjustedMana`, mirroring `CostAdjustment.adjust`): the spell's own
`RaiseCost$` / `ReduceCost$`, and the `RaiseCost` and `ReduceCost` static abilities on the
battlefield, the stack, the command zone and the card itself (its own statics only for a spell of
the face they are on, so Hearth Elemental's discount does not reach Stoke Genius), each tested with
Forge's private `CostAdjustment.checkRequirement` and reductions sized by
`applyReduceCostAbility` (both called by reflection; both only read the game). Left out: reductions
whose size the player chooses (`UpTo$`), raises that are not pure mana or depend on the chosen
modes or targets, statics that need the spell's targets (`ValidTarget$`; none are chosen yet), set
costs (Trinisphere), face-down casts, and convoke, improvise, delve, emerge, offering and assist.
This adds discounted cards (Eddymurk Crab, Hearth Elemental, Momo's flyers, ...) to the `idleOwn`,
`idleOpp` and `counter` misplay counts where they were castable only with the discount; runs
before 24 Nov counted them only at full price.

| Field | Definition |
|---|---|
| `endHand` | non-land cards in hand when the game ended (name → copies) |
| `endHandLands` | number of lands in hand when the game ended |
| `idleOwn` | name → turns of this player on which, at the start of the cleanup step, a card of that name was in hand and castable (timing ignored: the mana was untapped through the second main phase) |
| `idleOpp` | name → opponents' turns on which, at the start of the cleanup step, a card of that name was in hand and castable at instant speed (instant, flash, or a cast-with-flash static) |
| `counter` | for counterspells (a `Counter` spell, or a charm with a `Counter` mode): `passed` = opponents' spells that resolved (not fizzled) while a castable copy sat in hand that could target and counter them (checked when the spell was cast, counted when it resolved with the copy still in hand; one per spell); `passedMaxMv` = highest mana value among them; `cast` = times cast; `targets` / `targetMv` = spells it targeted and their summed mana value |
| `removal` | for spells with a harmful targeted effect on permanents (`Destroy`, `DealDamage`, `Fight`, `GainControl`, `ChangeZone` from the battlefield to anywhere else, `Pump` with negative toughness, `PutCounter` of `M1M1`; not when the targets are limited to your own permanents, not exile-and-return): `casts` = casts that targeted a permanent; `own` = casts that hit the caster's own permanent (a fight's own creature excepted); `poor` = casts with `own` or a target quality below 2/3; `quality` = summed target quality |
| `roles` | name → sorted tags from the card's scripted spells: `land`, `creature`, `instant`, `counter`, `removal`, `sweeper` (`DestroyAll`, `DamageAll`, `SacrificeAll`, battlefield `ChangeZoneAll`, negative `PumpAll`, `M1M1` `PutCounterAll`), `edict` (`Sacrifice` aimed at a player or opponents) |

Target quality of one harmful effect: the summed value of the opposing permanents it targeted
over the summed value of the same number of best legal opposing targets of the same kind
(creature or not) that the effect would have killed (damage and -X/-X against toughness minus
damage, destroy against indestructible, numbers only; other effects count every legal target),
capped at 1. Creatures are valued with `ComputerUtilCard.evaluateCreature`, other permanents by
mana value + 1. A cast's quality is the mean over its harmful effects; an effect that hit only
the caster's own permanents counts as 0. `POOR_TARGET` (2/3) must match `misplay.POOR_TARGET`.

### Decision snapshots (`snap=PATH`; read by the decision probe, `docs/ai-pilot-status.md`)

One JSON-lines file per game, written by the driver thread after the game (not for a game whose
thread would not stop). Line 1 is `{"type":"game"}` with `game` (job id), `seed`, `status`,
`winner`, `first`, `turns` and `seats` (`deck` name and `main` decklist per seat): the result is
there for analysis and must not reach whoever answers a case. Every other line is one decision:
`type` `decision`, `game`, `n` (order), `kind`, `seat`, `deck`, `opponentDeck`, `state`, `context`
and Forge's choice under `forge`.

| `kind` | Taken when | `context` | `forge` |
|---|---|---|---|
| `counter` | an opponent casts a spell while the player holds a counter that is castable (as in `counter.passed`) and could target it | `spell` (`id`, `name`, `manaValue`), `castableCounters` | `{"action":"counter","with":NAME}` if the player cast a counter at that spell, else `{"action":"pass","result":"resolved"\|"fizzled"\|"left the stack"}` |
| `main` | the active player's first main phase begins (once a turn) | `{}` | `cast` (spells the player cast from then to cleanup, `name`, `phase` and `targets`), `lands` played, `manaOpenAtCleanup` (free mana units, as below) |
| `attack` | the declare-attackers step begins and the active player has an untapped creature without summoning sickness or defender | `canAttack` (ids) | `attackers` (`id`, `name`, `attacking`: `opponent` or a planeswalker's name), sorted by id; `[]` when no one attacked |
| `main2` | the active player's second main phase begins and a non-land card in hand is castable (the tracker's check, sorcery timing) | `castable` (names) | `cast` (spells cast in that phase, `name` and `targets`), `lands` played in it |
| `upkeep` | the active player's upkeep begins and they hold a non-land card castable at instant speed | `castable` (names) | `cast` (spells cast in that step, `name` and `targets`), `lands` |
| `draw` | the active player's draw step: taken when the step's draw reaches their hand (the step's event comes before the draw), if they then hold an instant-speed castable card | `castable` (names) | `cast` (spells cast in that step, `name` and `targets`), `lands` |
| `endstep` | the opponent's end step begins and the player holds a non-land card castable at instant speed | `castable` (names) | `cast` (spells cast in that step, `name` and `targets`), `lands`; `[]` when the card was held |
| `block` | the declare-blockers step begins and the player is attacked (or their planeswalker is) and has an untapped creature | `attackers` (`id`, `name`, `attacking`: `you` or the planeswalker) | `blocks` (`blocker`, `name`, `attacker`); `[]` for no blocks |
| `mulligan` | each hand decided on before the first turn | `mulligansSoFar`, `onThePlay` | `{"action":"mulligan"}`, or `{"action":"keep","bottom":[names]}` (London: the cards put on the bottom) |

`state` holds only what the deciding player may know: `turn`, `phase`, `activePlayer` (`you` /
`opponent`), `you` and `opponent` (`life`, `poison` when above 0, `hand` for `you` only (sorted
names), `handCount`, `library` count, `landsPlayedThisTurn`, `manaOpen` = the tracker's free mana
units (`manaUnits`, see "Castable"), `manaOpenFree` = those of them that can be spent on anything,
`manaRestricted` = one entry per unit with a spending rule (`source` name, `rule` = the ability's
"Spend this mana only ..." sentence, `onlyUnderRule`: true when the unit makes mana only under the
rule, false when only some of its colours need it, as Cavern of Souls' coloured mana does),
`thisTurn` (`crimes`, `lifeGained`, `lifeLost`, `cardsDrawn`, `tokensCreated` from Forge's
per-turn counters, `creaturesDied` (names, tokens marked) as the tracker saw them move from the
battlefield to a graveyard, `sacrificed`, `discarded`), for `opponent` only `knownInHand` (cards
in their hand the deciding player has seen: returned there from a public zone, or in their hand
when a hand-revealing effect of the deciding player resolved: a `Discard` with a `Reveal...` mode
such as Duress, or `RevealHand`; a card is forgotten once it leaves the hand), `battlefield`,
`graveyard`, face-up `exile`), `abilitiesThisTurn` and `abilitiesLastTurn` (`you` / `opponent`:
`items` = activated abilities and triggers as they went on the stack, `source`, `kind` ability /
trigger, `text` = Forge's stack text with players written you / opponent and its bracketed
annotations dropped, face-down sources unnamed and without text for the other player; at most 25 a
player and turn, `more` counts the rest; mana abilities do not use the stack and are not listed),
and `stack`
(`name`, `controller`, `kind` spell / ability / trigger, `targets`). A permanent: `id`, `name`,
`types`, `tapped`, for creatures `power`, `toughness`, `damage` and `sick` (when present),
`counters`, `attachedTo` (an id), `token`; a token also has `text` (its script's Oracle text, else
the ability text Forge shows for it; `""` for a vanilla token). `chosen` (when anything is set)
holds the choices made for the permanent, from the card's `getChosen*` / `getNamedCards` fields:
`type`, `type2`, `colors`, `player` (`you` / `opponent`), `number`, `cards` (names, with the id for
a permanent), `named`, `mode`, `direction`, `evenOdd`, `sector`. On the deciding player's own
permanents they come from the card (secret choices included); on the opponent's from the public
card view, where a secret choice stays unset until revealed, and chosen cards only when they are
in a public zone. `state` also has `spellsThisTurn` and `spellsLastTurn` (`you` / `opponent`:
names of spells cast, copies left out, an opposing face-down spell as `face-down spell`). Cast
entries' `targets` (and the stack's) are `Name (id)` for cards, `spell Name`, `you` / `opponent`,
over the spell's sub-abilities and chosen modes. These fields were added 24 Nov 2026. Opposing face-down cards are shown as face-down, never
named; the opponent's hand and library order never appear. A mulligan's state is the one taken
when the last card of that hand was drawn (the mulligan event fires only after the new hand is
drawn). A decision still open when the game ends gets `{"unresolved":"game ended"}`.

Snapshots are taken from the tracker's handlers and obey its rules below (read only). Checked
23 Nov 2026: 90 seed-1 games of three pairings with snapshots are identical to the same games
played by the driver before snapshots existed, and 40 games with and without them agree record for
record (`VALIDATION.md`, "Decision snapshots"); the same 90 again after `main2` and `endstep`
were added, and again after `upkeep` and `draw`. The 24 Nov additions (token text, `chosen`, cast
targets, the spells of this turn and the last, spree costs) were checked against the step B run
(`runs/probe-b`, old driver): 180 of 180 games of three planning decks' gauntlets identical; the
snapshots differ only by the new fields and by spree cards (Three Steps Ahead, Lively Dirge) no
longer counted castable without a payable mode, which also changes those cards' `idleOwn`,
`idleOpp` and `counter` misplay counts. The round-3 additions (cost changes, the restricted-mana
split, `thisTurn`, `knownInHand`, the abilities of this turn and the last) were checked the same way
on the whole step B run (`runs/probe-b3` against `runs/probe-b`): 419 of 420 games identical; the
snapshots differ from `runs/probe-b2` only by the new fields and by discounted cards (Eddymurk
Crab, Sapling Nursery, Sunderflock, Momo's Dragons, Hearth Elemental) added to castable lists,
which adds 71 `main2` / `upkeep` / `draw` / `endstep` decisions and removes none. The one other game
(Four-Color Control against Orzhov Lifegain, game 6) does not replay even on the old driver without
snapshots (18, 22 and 16 turns in five runs): some decision in it depends on the clock, so 419 of
420 is what to expect from that run.

### LLM pilot (`decide=`; driven by `tools/llm_pilot/pilot.py`, design in `docs/llm-pilot-plan.md`)

`decide=0,1:mulligan,main,attack,block,counter,endstep` (seats, then kinds; any subset) turns it on.
Without it nothing below runs and the job line, the controllers and every record are what they were.

- **Controllers.** Each seat's lobby player is a `PilotLobby` (a `LobbyPlayerAi` with the profile,
  avatar and sleeve of the one `createAi` made, so no random number is drawn differently) whose
  `createIngamePlayer` makes a `PilotController extends PlayerControllerAi` exactly where Forge
  makes its own. Seats not in `decide=` pass everything to Forge. Monte Carlo settings still apply.
- **Decisions.** Snapshots are always on (the tracker's own, as with `snap=`). Every `main`,
  `attack`, `block`, `endstep` and `counter` snapshot of a deciding seat is a decision keyed `n<N>`
  (the snapshot's `n`); mulligans are keyed `m<seat>.<mulligans so far>`, with a line in the snapshot
  format whose `n` is that key (the tracker's mulligan snapshots come too late). The first hand's is
  taken in `mulliganKeepHand`. In this Forge the London bottoming happens inside `mulligan()`, right
  after the new seven are drawn and before the next keep question (`LondonMulligan.mulliganDraw`), so
  every later one (which cards go to the bottom, then keep or mulligan) is taken in
  `tuckCardsViaMulligan`, with the seven-card hand the tracker's snapshot also shows; the next
  `mulliganKeepHand` returns its keep half. Forge's own keep rule may call the tuck method to judge a
  hand; no answer applies inside it. Each
  decision's hash is the SHA-256 of its line (the snapshot line without `forge`).
- **Close filter** (`Pilot.isClose`, the probe's `close_spot` without its clause that reads Forge's
  choice): mulligan = 2 or 5 lands in hand, or after a mulligan; main = turn 2 or later and two or more
  distinct non-land hand cards with mana value (front face; cheaper half of a split card) at most the
  free mana units, +1 if a land is in hand and none was played this turn; attack = two or more can
  attack, or the opponent has an untapped creature; block = an untapped creature and (two or more of
  them, or two or more attackers); endstep and counter = always. Only close decisions are answered;
  the rest stay Forge's. Checked against `close_spot` by `tools/llm_pilot/crosscheck.py`.
- **Answers file** (`answers=PATH`): one line per decision, `KEY<TAB>HASH<TAB>PAYLOAD`; `HASH` `*`
  skips the check. Payload grammar in `tools/llm_pilot/payload.py`; `forge` lets Forge decide.
- **Pausing.** At the first close decision with no answer the decision is recorded as the pending
  case and a stop flag is set (the tracker runs inside Forge's event bus, which swallows exceptions);
  the next call to any overridden controller method ends the game (`setGameOver(Draw)`) and returns a
  harmless default. An answer whose hash differs stops the game the same way. Status `pending` or
  `diverged` replaces `ok`. `dry=1` never stops: every decision is recorded with its close flag and
  hash (the cross-check and decision counts).
- **Carrying out an answer.** Forge always decides first, so an answer equal to Forge's choice changes
  nothing, not even the random stream. Mulligan: keep/mulligan; the bottom cards by name (an answer
  of "mulligan" after a mulligan leaves the bottoming to Forge, as that hand goes back anyway). Attack and
  block: Forge's declaration is replaced by the answer's (`CombatUtil.canAttack` / `canBlock` per
  item; an illegal item is left out), and Forge's is restored if `validateAttackers` /
  `validateBlocks` rejects the whole. Main (own turn, first main phase to cleanup) and endstep (that
  end step): with an empty stack only the named spells may be cast (by name and count; counted off
  on the tracker's cast events) and only the named land played (`-`: none; once it is played, any
  further land drop is free). When Forge picks something else, it chooses again among what is
  allowed with its own ranking (`AiController.chooseSpellAbilityToPlayFromList`, by reflection);
  when it passes, the plan's due items are forced once each: in the first main phase the `before`
  items (and the named land with them), in the second the `before` and `after` items and the land,
  in the end step all of them; `during` items are allowed, never forced. A forced cast uses the
  answer's target if `canTarget` allows it, else `AiController.doTrigger(sa, true)` picks one, and
  needs `ComputerUtilCost.canPayCost`. A spell Forge casts on its own with a different target than
  the plan's is re-aimed when the plan's target is legal. With something on the stack only counter
  answers apply: `pass` takes counterspells aimed at that spell out of Forge's options; `counter=X`
  lets Forge act first and casts X at the spell when Forge would pass. Everything that cannot be
  carried out falls back to Forge and is logged with its reason.
  An answer that never comes due is closed out and logged too (`Pilot.closeOut`, at every phase
  change and at game end): an attack or block that Forge never asked for (for example only an
  unblockable attacker), a main or endstep item still uncast when its window ended, a counter whose
  spell left the stack first. So every answer is either carried out or has a logged fallback.
- **Lands that ask for life** (`payland=all` or `payland=KEY`, off by default). Forge itself decides
  whether to pay 2 life for a shock land (`TapAi.willPayUnlessCost`): only when a card in hand costs
  exactly the number of lands, and never with a look at the plan. So a plan that needed the new shock
  land's mana failed 86% of the time for Jund in stage 2. With the option the life is paid when the
  plan's uncast spells cost more than the mana available without the land (and life is above 3).
  Stages 1 and 2 ran without it; use `payland=all` (`Job.pay_land`) in any new stage. It changes the
  games, so never switch it on inside a run.
- **Result.** The result line adds `pilot`: `pending` (`key`, `hash`, `decision` = the case line, or
  null), `diverged` (a key or null), `game` (the snapshot head: `first`, both seats' decks and main
  lists, for rendering the case) and `decisions` (per decision reached: `key`, `kind`, `seat`,
  `close`, `hash`, `answered`, `fallbacks`).
- **Checked (7 Dec 2026, `tools/llm_pilot/crosscheck.py` on all 420 games of step B,
  `runs/probe-b3`).** In dry mode 419 games are identical to the originals, record and snapshot file
  byte for byte; the other is the one game that does not replay on any driver
  (`four-color-control|orzhov-lifegain|6`). The close flag agrees with `close_spot` on all 12,410
  decisions of those games. With Forge's own choice as the answer to every close decision, given all
  at once, 417 of 419 replay identically with no fallback; 2 stop as `diverged` (a state hash
  differs at n28 and n43). The likely cause: Forge tried a spell it then did not cast (no cast event),
  the whitelist refuses that try, and the re-choice draws random numbers the original did not. Known
  limit, about 0.5% of games; pilot games themselves replay deterministically, because their answers
  are recorded against the pilot game's own states, not the baseline's.

## Behaviour that matters

- `MyRandom` is seeded before anything that consumes randomness, so a seed replays a game
  exactly, unless Monte Carlo is `on` or `max` (they think against a clock).
- **Monte Carlo `fixed` replays from the seed.** A seat playing it gets Forge's maximum-strength
  Flat Monte Carlo (`setFlatMonteCarloMaxOverride`) switched to a counted search with
  `AiController.setFlatMonteCarloCountOnly(true)` (Forge patch 0020; a build without it makes the
  game an `error` that names the patch), and the game's `AI_TIMEOUT` is raised to 1,000,000 s so
  no AI decision of either seat, searched or heuristic, is ever cut short by the clock. The
  budget is in the patch (`FlatMonteCarloPicker.Config.counted`): per decision at most 3 approved
  plays + 1 other target + 2 discovered plays + holding, 4 rounds for every line and 2 more for
  the lines still in the race, and at most 100 rollouts per player per game turn before the
  rest of that turn goes to the heuristics (this counted turn budget is what ends a turn in which
  the search keeps choosing a play that cannot be put on the stack). `fixed` is refused on a heap of 768 MB or less, where Forge
  shrinks its search to phone size. What still reads the clock in such a game: the job's own
  `timeout` (a game stopped by it is a `timeout`, not a replay; the runner gives fixed games
  1,800 s), and Forge's `StormSolver` (only for decks whose plan Forge classifies as a tutor-storm combo, a 4 s budget; not exercised by the
  measurements in `VALIDATION.md`).
- **Monte Carlo `deep` is `fixed` at a larger budget.** The driver also calls
  `AiController.setFlatMonteCarloCountedDepth(DEEP_DEPTH)` (8; `Config.counted(depth)` in patch
  0020): at most 8 approved + 2 other targets + 5 discovered plays + holding, 32 rounds and 16 more,
  800 rollouts a turn. Pruning keeps the real growth smaller: 23.6 rollouts a decision against 6.6
  for `fixed`, about 3.5 times its engine time; it plays no better than `fixed` (`VALIDATION.md`, "The pilot" (iv)). Everything said above about `fixed` (no clock,
  replays from the seed, heap, timeout) holds for `deep`. `fixed` never calls the depth setter,
  so its games are the same on builds with and without it.
- After every game with Monte Carlo the driver prints `FlatMonteCarloStats.summary()` to stderr
  (the worker log) under a `[mtgsim] Monte Carlo in game <id>` line; the counters are reset at
  the start of each such game (one game at a time per JVM). `tools/mc_cost.py` adds them up.
- Each job builds a new `Match`, so every game has its own coin flip, unless `first=0`: then the
  driver sets the match's `lastOutcome` (reflection) to an empty `GameOutcome(Draw, [])`, Forge
  asks the first non-winner in seat order, seat 0, and its AI always chooses to play.
- `sideboard=1`: each seat's deck is changed against the other seat's **main** deck by Forge's own
  `forge.ai.SideboardAdvisor` (card roles read from Oracle text, at most 7 swaps, creature for
  creature, cost within 1), on copies of the cached decks, using a throwaway `Match` to create
  the card objects. Then `MyRandom` is re-seeded with the job's seed, so a sideboarded game replays
  from its seed like any other. Boarding is always from the main decks, not from the previous
  game's lists, and the advisor knows nothing of the previous game's result. Its plans are by text
  pattern and sometimes odd (Boros Dwarves boards Rest in Peace in against Azorius Control;
  Azorius Control changes nothing against Dwarves): results are "with Forge's sideboarding".
- A game runs on its own thread with a 64 MB stack. Past the timeout it is ended as a draw; if the
  thread will not stop, the result carries `restart: true` and the process exits with code 3,
  and the runner starts a fresh JVM.
- Card tracking: `opening` = hand when the first turn begins (after mulligans); `drawn` = library
  to hand after that; `played` = spells cast (not abilities or triggers) plus land drops. The
  tracker swallows its own exceptions so it can never break a game.
- **The tracker must not change how games play.** Its handlers run synchronously on the game
  thread, so it may only read state: no `MyRandom`, no AI memory, no `setActivatingPlayer`, no
  copies of spells or cards. That is why it does its own mana check: `ComputerUtilMana`'s payment
  test can roll `MyRandom` (mana reservation) and writes `AiCardMemory`. `canTarget`,
  `canTargetSpellAbility`, the restriction checks, `CostPart.canPay` and `evaluateCreature` were
  read to confirm they only read. After changing the tracker, replay a seeded match with the old
  and new driver and compare every game (`VALIDATION.md`, "Misplay tracking").
- Games end with a stderr line in the worker log when the tracker ignored errors or skipped
  castability checks for spells without an activating player, naming the cards.
- Optional or newer Forge APIs (per-player profiles, per-player Monte Carlo) are reached by
  reflection and fail loudly if missing rather than being silently ignored.
- A `profile=` the JVM did not load makes that game an `error` (Forge would otherwise use the
  `AiProps` enum defaults, which differ from Default.ai). An empty `profile=` plays Forge's
  preferred profile, pinned to Default at startup.
- It relies on Forge internals, so it is tied to `FORGE_PINNED_REF` in `mtgsim/forge.py`.
