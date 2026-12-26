/*
 * ForgeBridge - a small headless driver that lets mtgsim run AI-vs-AI games on the Forge engine.
 *
 * Forge already ships a "sim" command, but it plays every game after the first inside one match,
 * where the previous game's loser always goes first. That correlates play/draw with results and
 * pulls measured win rates towards 50%. This driver instead starts a fresh match for every game
 * (so each game gets its own coin flip), seeds each game individually, and reports structured
 * results (who went first, turns, mulligans, which cards were seen and played) as one JSON object
 * per line, instead of a text log that has to be scraped.
 *
 * Protocol (line based, UTF-8):
 *   stdout: {"type":"ready",...} once the card database is loaded, then one result line per job.
 *   -Dmtgsim.aiProfileDir=<folder> makes Forge load its AI profiles (*.ai) from that folder instead of
 *           res/ai; the ready line then names it ("aiProfileDir") and counts them ("aiProfiles").
 *   stdin : one job per line, tab separated key=value fields:
 *             id=<text> seed=<long> timeout=<seconds> format=<GameType> mc=<off|on|max|fixed|deep>
 *             log=<path or empty> deck=<path> deck=<path> ... profile=<name or empty> ...
 *             seatmc=<off|on|max|fixed|deep|empty> ...   (per seat, in deck order; empty follows mc=)
 *           "fixed" is Monte Carlo with a counted budget that never reads the clock, so the game still
 *           replays from its seed; it needs mtgsim's Forge patch 0020 (applied by `mtgsim setup --build`).
 *           "deep" is the same counted search at depth DEEP_DEPTH: a larger budget, still replayable.
 *           the line "quit" ends the process.
 * Everything Forge itself prints is redirected to stderr so stdout carries only the protocol.
 *
 * This file is compiled against the Forge jar by `mtgsim setup`. Forge is licensed under
 * GPL-3.0 and this driver links against its classes, so GPL-3.0 terms apply to this driver
 * if it is distributed.
 */

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import com.google.common.eventbus.Subscribe;

import forge.GuiDesktop;
import forge.LobbyPlayer;
import forge.ai.AiProfileUtil;
import forge.ai.SideboardAdvisor;
import forge.ai.simulation.FlatMonteCarloStats;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameLogEntry;
import forge.game.GameOutcome;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventTurnBegan;
import forge.game.player.Player;
import forge.game.player.PlayerOutcome;
import forge.game.player.PlayerStatistics;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.item.IPaperCard;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.util.BuildInfo;
import forge.util.MyRandom;

// Used only by the Tracker's misplay signals (kept together so edits elsewhere merge cleanly).
import java.util.Set;
import java.util.TreeSet;
import forge.ai.ComputerUtilCard;
import forge.card.CardStateName;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.ability.ApiType;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.cost.CostAdjustment;
import forge.game.ability.AbilityUtils;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.event.GameEventSpellResolved;
import forge.game.event.GameEventTurnPhase;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityRestriction;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;

// Used only by the Tracker's decision snapshots (job field snap=PATH).
import java.io.OutputStreamWriter;
import java.io.Writer;
import com.google.common.collect.Multimap;
import com.google.common.collect.Multiset;
import forge.game.GameEntity;
import forge.game.GameEntityView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventMulligan;

// Used only by the LLM pilot (job field decide=).
import forge.game.GameObject;
import forge.game.combat.CombatUtil;

public final class ForgeBridge {
    /** Exit code telling the Python runner that the JVM is no longer trustworthy and must be restarted. */
    private static final int EXIT_RESTART = 3;
    /** Game threads get a large stack: deep trigger chains otherwise overflow the default one. */
    private static final long GAME_STACK_BYTES = 64L * 1024 * 1024;
    /** Monte Carlo settings a job may ask for; anything else is an error rather than a silent "on". */
    private static final Set<String> MC_MODES = new HashSet<>(Arrays.asList("off", "on", "max", "fixed", "deep"));
    /**
     * Depth of the counted search a "deep" seat plays (AiController.setFlatMonteCarloCountedDepth, Forge patch 0020):
     * eight approved and five discovered lines, two target variants, 32 rounds plus 16, 800 rollouts a turn (about 3.6
     * times the rollouts a decision of "fixed", depth 1, and 3.5 times its engine time, VALIDATION.md).
     */
    private static final int DEEP_DEPTH = 8;
    /**
     * Forge's AI gives up on a decision after Game.AI_TIMEOUT seconds (5 by default), which makes play depend on how
     * fast the machine is. A game with a "fixed" seat gets a limit no game reaches; the job's own timeout still ends it.
     */
    private static final int UNREACHABLE_AI_TIMEOUT_SECONDS = 1_000_000;
    /** At or below this heap Forge shrinks its Monte Carlo search to phone size and checks free memory between rollouts. */
    private static final long MIN_FIXED_HEAP_BYTES = 768L << 20;

    private static final Map<String, Deck> DECK_CACHE = new HashMap<>();
    /** The AI profiles this JVM loaded; a seat asking for any other name fails instead of silently using defaults. */
    private static final Set<String> PROFILES = new HashSet<>();

    private ForgeBridge() { }

    public static void main(final String[] args) throws Exception {
        String profileDir = "";
        final PrintStream proto = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true, "UTF-8"));
        System.setProperty("java.awt.headless", "true");

        try {
            GuiBase.setInterface(new GuiDesktop());
            FModel.initialize(null, prefs -> {
                // Pin every preference that changes how games play out, so results do not depend
                // on whatever a local Forge profile happens to contain.
                prefs.setPref(FPref.UI_CURRENT_AI_PROFILE, "Default");
                prefs.setPref(FPref.UI_ENABLE_AI_CHEATS, false);
                prefs.setPref(FPref.FILTERED_HANDS, false);
                return null;
            });
            profileDir = loadProfiles(System.getProperty("mtgsim.aiProfileDir", ""));
        } catch (final Throwable t) {
            proto.println("{\"type\":\"fatal\",\"error\":" + quote(stackTrace(t)) + "}");
            System.exit(2);
        }

        proto.println("{\"type\":\"ready\",\"forgeVersion\":" + quote(BuildInfo.getVersionString())
                + ",\"java\":" + quote(System.getProperty("java.version"))
                + (profileDir.isEmpty() ? "" : ",\"aiProfileDir\":" + quote(profileDir) + ",\"aiProfiles\":" + PROFILES.size())
                + "}");

        final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.strip();
            if (line.isEmpty()) {
                continue;
            }
            if ("quit".equals(line)) {
                break;
            }
            final Job job = Job.parse(line);
            final Result result = runGame(job);
            proto.println(result.json);
            if (result.jvmTainted) {
                System.exit(EXIT_RESTART);
            }
        }
        System.exit(0);
    }

    /**
     * Forge loads its AI profiles from res/ai once, inside FModel.initialize. mtgsim gives every run a
     * folder of its own (Forge's profiles plus mtgsim's, the user's and the run's) so that generated
     * profiles never have to be written into the Forge installation; loading it replaces Forge's set.
     * Returns the folder's absolute path, or "" when Forge's own folder is used.
     */
    private static String loadProfiles(final String dir) {
        String loadedFrom = "";
        if (!dir.isEmpty()) {
            final File folder = new File(dir);
            if (!folder.isDirectory()) {
                throw new IllegalArgumentException("AI profile folder not found: " + dir);
            }
            loadedFrom = folder.getAbsolutePath();
            try {
                AiProfileUtil.loadAllProfiles(loadedFrom);
            } catch (final IllegalArgumentException e) {
                // AiProps.valueOf rejects a setting this Forge version does not have
                throw new IllegalArgumentException("an AI profile in " + dir
                        + " has a setting this Forge version does not know: " + e.getMessage(), e);
            }
        }
        PROFILES.clear();
        PROFILES.addAll(AiProfileUtil.getAvailableProfiles());
        if (!dir.isEmpty() && PROFILES.isEmpty()) {
            throw new IllegalArgumentException("no AI profiles (*.ai) in " + dir);
        }
        return loadedFrom;
    }

    // ------------------------------------------------------------------ jobs

    private static final class Job {
        String id = "";
        long seed;
        int timeoutSeconds = 180;
        String format = "Constructed";
        String monteCarlo = "off";
        String logPath = "";
        /** Where to write the decision snapshots (one JSON line each); empty: none are taken. */
        String snapPath = "";
        final List<String> decks = new ArrayList<>();
        final List<String> profiles = new ArrayList<>();
        final List<String> seatMonteCarlo = new ArrayList<>();
        /** -1: the engine's coin flip decides who starts; 0: seat 0 starts (the loser of a match's previous game). */
        int firstSeat = -1;
        /** Games after the first of a match: each seat sideboards against the other seat's main deck first. */
        boolean sideboard = false;
        /** Only report the sideboarding of {@link #sideboard}; no game is played (mtgsim sideboard). */
        boolean planOnly = false;
        /** The LLM pilot: "SEATS:KINDS" (empty: off), the game's answers file, and dry=1 (record decisions, never stop). */
        String decide = "";
        String answersPath = "";
        boolean dry = false;
        /** With decide: pay life for a land to enter untapped when the seat's plan needs it: "all", or one decision's key. */
        String payLand = "";

        static Job parse(final String line) {
            final Job job = new Job();
            for (final String field : line.split("\t")) {
                final int eq = field.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                final String key = field.substring(0, eq);
                final String value = field.substring(eq + 1);
                switch (key) {
                    case "id": job.id = value; break;
                    case "seed": job.seed = Long.parseLong(value); break;
                    case "timeout": job.timeoutSeconds = Integer.parseInt(value); break;
                    case "format": job.format = value; break;
                    case "mc": job.monteCarlo = value; break;
                    case "log": job.logPath = value; break;
                    case "snap": job.snapPath = value; break;
                    case "deck": job.decks.add(value); break;
                    case "profile": job.profiles.add(value); break;
                    case "seatmc": job.seatMonteCarlo.add(value); break;
                    case "first": job.firstSeat = Integer.parseInt(value); break;
                    case "sideboard": job.sideboard = "1".equals(value); break;
                    case "planonly": job.planOnly = "1".equals(value); break;
                    case "decide": job.decide = value; break;
                    case "answers": job.answersPath = value; break;
                    case "dry": job.dry = "1".equals(value); break;
                    case "payland": job.payLand = value; break;
                    default: break;
                }
            }
            return job;
        }
    }

    private static final class Result {
        final String json;
        final boolean jvmTainted;

        Result(final String json, final boolean jvmTainted) {
            this.json = json;
            this.jvmTainted = jvmTainted;
        }
    }

    // ------------------------------------------------------------- game loop

    private static Result runGame(final Job job) {
        final long started = System.currentTimeMillis();
        try {
            return runGameUnchecked(job, started);
        } catch (final Throwable t) {
            final StringBuilder sb = new StringBuilder();
            sb.append("{\"type\":\"result\",\"id\":").append(quote(job.id));
            sb.append(",\"status\":\"error\",\"winner\":-1,\"error\":").append(quote(stackTrace(t)));
            sb.append(",\"ms\":").append(System.currentTimeMillis() - started).append('}');
            return new Result(sb.toString(), false);
        }
    }

    private static Result runGameUnchecked(final Job job, final long started) throws Exception {
        if (job.decks.size() < 2) {
            throw new IllegalArgumentException("a game needs at least two decks");
        }

        // Seed before anything that might consume randomness (deck preparation, coin flip, shuffles).
        MyRandom.setRandom(new Random(job.seed));

        final GameType type = GameType.valueOf(job.format);
        final GameRules rules = new GameRules(type);
        rules.setAppliedVariants(EnumSet.of(type));
        rules.setGamesPerMatch(1);
        rules.setSimTimeout(job.timeoutSeconds);

        if (job.firstSeat != -1 && job.firstSeat != 0) {
            throw new IllegalArgumentException("first=" + job.firstSeat + ": only seat 0 can be told to start");
        }
        final List<Deck> decks = new ArrayList<>();
        for (int i = 0; i < job.decks.size(); i++) {
            decks.add(loadDeck(job.decks.get(i)));
        }
        List<List<String>> swaps = null;
        if (job.sideboard) {
            if (decks.size() != 2) {
                throw new IllegalArgumentException("sideboarding needs exactly two decks");
            }
            swaps = new ArrayList<>();
            final List<Deck> boarded = sideboardDecks(rules, decks, job, swaps);
            if (job.planOnly) {
                final StringBuilder plan = new StringBuilder("{\"type\":\"result\",\"id\":").append(quote(job.id));
                plan.append(",\"status\":\"plan\",\"winner\":-1,\"sideboard\":").append(swapsJson(swaps));
                plan.append(",\"ms\":").append(System.currentTimeMillis() - started).append('}');
                return new Result(plan.toString(), false);
            }
            decks.clear();
            decks.addAll(boarded);
            // the advisor built throwaway card objects; start the game's random stream exactly where an unboarded game would
            MyRandom.setRandom(new Random(job.seed));
        }

        final Pilot pilot = job.decide.isEmpty() ? null : new Pilot(job.decide, job.answersPath, job.dry);
        if (pilot != null) {
            pilot.payLand = job.payLand;
        }
        final List<RegisteredPlayer> seats = new ArrayList<>();
        for (int i = 0; i < decks.size(); i++) {
            final Deck deck = decks.get(i);
            final RegisteredPlayer rp = type == GameType.Commander
                    ? RegisteredPlayer.forCommander(deck) : new RegisteredPlayer(deck);
            final String profile = i < job.profiles.size() ? job.profiles.get(i) : "";
            final LobbyPlayer lobby = createAi("Seat" + (i + 1), profile);
            rp.setPlayer(pilot == null ? lobby : new PilotLobby((forge.ai.LobbyPlayerAi) lobby, pilot, i));
            seats.add(rp);
        }

        final Match match = new Match(rules, seats, "mtgsim");
        if (job.firstSeat == 0) {
            forceSeatZeroFirst(match);
        }
        final Game game = match.createGame();
        invokeIfPresent(game, "setNoGUIUser");
        if (!MC_MODES.contains(job.monteCarlo)) {
            throw new IllegalArgumentException("unknown Monte Carlo setting \"" + job.monteCarlo + "\"");
        }
        for (final String mode : job.seatMonteCarlo) {
            if (!mode.isEmpty() && !MC_MODES.contains(mode)) {
                throw new IllegalArgumentException("unknown Monte Carlo setting \"" + mode + "\"");
            }
        }
        if (!"off".equals(job.monteCarlo)) {
            setFieldIfPresent(game, "AI_FLAT_MONTE_CARLO", Boolean.TRUE);
            if ("max".equals(job.monteCarlo) || isCounted(job.monteCarlo)) {
                setFieldIfPresent(game, "AI_FLAT_MONTE_CARLO_MAX", Boolean.TRUE);
            }
        }

        applySeatMonteCarlo(game, seats, job.seatMonteCarlo);
        final boolean searching = applyFixedMonteCarlo(game, seats, job);
        if (searching) {
            FlatMonteCarloStats.reset(); // counters are per JVM; one game at a time runs here
        }

        final Tracker tracker = new Tracker(game, seats);
        if (!job.snapPath.isEmpty() || pilot != null) {
            final List<String> names = new ArrayList<>();
            for (final Deck deck : decks) {
                names.add(deck.getName());
            }
            tracker.enableSnapshots(job.id, names);
            if (pilot != null) {
                pilot.game = game;
                pilot.tracker = tracker;
                pilot.deckNames = names;
                tracker.pilot = pilot;
            }
        }
        game.subscribeToEvents(tracker);

        final Throwable[] failure = new Throwable[1];
        final Thread gameThread = new Thread(null, () -> {
            try {
                match.startGame(game);
            } catch (final Throwable t) {
                failure[0] = t;
            }
        }, "mtgsim-game", GAME_STACK_BYTES);
        gameThread.setDaemon(true);
        gameThread.start();
        gameThread.join(job.timeoutSeconds * 1000L);

        boolean timedOut = false;
        boolean tainted = false;
        if (gameThread.isAlive()) {
            timedOut = true;
            try {
                game.setGameOver(GameEndReason.Draw);
            } catch (final Throwable ignored) {
                // the game thread may be mid-update; ending it is best effort
            }
            gameThread.interrupt();
            gameThread.join(15000L);
            // A game thread that will not stop keeps consuming the shared random stream and CPU;
            // nothing run after it in this JVM can be trusted, so ask to be restarted.
            tainted = gameThread.isAlive();
        }
        if (game.getOutcome() == null && !tainted) {
            try {
                game.setGameOver(GameEndReason.Draw);
            } catch (final Throwable ignored) {
                // reported as an error below
            }
        }

        final GameOutcome outcome = tainted ? null : game.getOutcome();
        String status = timedOut ? "timeout" : (failure[0] != null || outcome == null) ? "error" : "ok";
        if (pilot != null && pilot.stop && !timedOut && !tainted) {
            status = pilot.diverged != null ? "diverged" : "pending";
        }

        int winner = -1;
        if ("ok".equals(status) && !outcome.isDraw()) {
            final RegisteredPlayer winningSeat = outcome.getWinningPlayer();
            winner = winningSeat == null ? -1 : seats.indexOf(winningSeat);
        }

        final StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"type\":\"result\",\"id\":").append(quote(job.id));
        sb.append(",\"status\":").append(quote(status));
        sb.append(",\"seed\":").append(job.seed);
        sb.append(",\"winner\":").append(winner);
        sb.append(",\"first\":").append(tracker.firstSeat);
        sb.append(",\"turns\":").append(tracker.lastTurn);
        sb.append(",\"endReason\":").append(outcome == null ? "null" : quote(String.valueOf(outcome.getWinCondition())));
        sb.append(",\"ms\":").append(System.currentTimeMillis() - started);
        sb.append(",\"restart\":").append(tainted);
        if (searching && !tainted) {
            // Only games with Monte Carlo carry this, so records of games without it are unchanged.
            sb.append(",\"mc\":{\"decisions\":").append(FlatMonteCarloStats.getDecisions());
            sb.append(",\"rollouts\":").append(FlatMonteCarloStats.getRollouts());
            sb.append(",\"failures\":").append(FlatMonteCarloStats.getFailureCount()).append('}');
            System.err.println("[mtgsim] Monte Carlo in game " + job.id + " (" + (System.currentTimeMillis() - started)
                    + " ms, status " + status + "):\n" + FlatMonteCarloStats.summary());
        }
        if (swaps != null) {
            sb.append(",\"sideboard\":").append(swapsJson(swaps));
        }
        if (pilot != null && !tainted) {
            if (!pilot.stop) {
                try {
                    pilot.closeOut(null, true);
                } catch (final Throwable t) {
                    System.err.println("mtgsim: pilot close-out failed: " + t);
                }
            }
            final List<String> entries = new ArrayList<>();
            for (final Pilot.Entry e : pilot.entries) {
                entries.add(e.json());
            }
            sb.append(",\"pilot\":{\"pending\":").append(pilot.pendingJson == null ? "null" : pilot.pendingJson);
            sb.append(",\"diverged\":").append(quote(pilot.diverged));
            sb.append(",\"game\":").append(gameHead(job, "pending".equals(status) ? "pending" : status, winner, tracker, decks));
            sb.append(",\"decisions\":[").append(String.join(",", entries)).append("]}");
        }
        if (failure[0] != null) {
            sb.append(",\"error\":").append(quote(stackTrace(failure[0])));
        }

        final Map<RegisteredPlayer, PlayerStatistics> stats = new HashMap<>();
        if (outcome != null) {
            for (final Map.Entry<RegisteredPlayer, PlayerStatistics> e : outcome) {
                stats.put(e.getKey(), e.getValue());
            }
        }
        if (!tainted) {
            tracker.finish(); // reads the final hands; never throws
        }
        sb.append(",\"players\":[");
        for (int i = 0; i < seats.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            final Deck deck = decks.get(i);
            final PlayerStatistics ps = stats.get(seats.get(i));
            final PlayerOutcome po = ps == null ? null : ps.getOutcome();
            sb.append("{\"mainCount\":").append(deck.getMain().countAll());
            sb.append(",\"sideCount\":").append(deck.get(DeckSection.Sideboard) == null ? 0
                    : deck.get(DeckSection.Sideboard).countAll());
            sb.append(",\"life\":").append(tainted ? "null" : String.valueOf(tracker.lifeOf(i)));
            sb.append(",\"mulligans\":").append(ps == null ? "null" : String.valueOf(ps.getMulliganCount()));
            sb.append(",\"turns\":").append(ps == null ? "null" : String.valueOf(ps.getTurnsPlayed()));
            sb.append(",\"lossReason\":").append(po == null || po.lossState == null ? "null"
                    : quote(String.valueOf(po.lossState)));
            sb.append(",\"altWin\":").append(po == null || po.altWinSourceName == null ? "null"
                    : quote(po.altWinSourceName));
            sb.append(",\"opening\":").append(countsJson(tracker.opening.get(i)));
            sb.append(",\"drawn\":").append(countsJson(tracker.drawn.get(i)));
            sb.append(",\"played\":").append(countsJson(tracker.played.get(i)));
            sb.append(tracker.misplayJson(i, !tainted));
            sb.append('}');
        }
        sb.append("]}");

        if (!job.logPath.isEmpty() && !tainted) {
            writeGameLog(game, job.logPath);
        }
        if (!job.snapPath.isEmpty() && !tainted) {
            writeSnapshots(job.snapPath, gameHead(job, status, winner, tracker, decks), tracker.snapshotLines());
        }
        return new Result(sb.toString(), tainted);
    }

    /** The snapshot file's first line (and the pilot's game head): the game, its result and both seats' main decks. */
    private static String gameHead(final Job job, final String status, final int winner, final Tracker tracker,
                                   final List<Deck> decks) {
        final StringBuilder head = new StringBuilder("{\"type\":\"game\",\"game\":").append(quote(job.id));
        head.append(",\"seed\":").append(job.seed).append(",\"status\":").append(quote(status));
        head.append(",\"winner\":").append(winner).append(",\"first\":").append(tracker.firstSeat);
        head.append(",\"turns\":").append(tracker.lastTurn).append(",\"seats\":[");
        for (int i = 0; i < decks.size(); i++) {
            final Map<String, Integer> main = new TreeMap<>();
            for (final Map.Entry<PaperCard, Integer> e : decks.get(i).getMain()) {
                main.merge(e.getKey().getName(), e.getValue(), Integer::sum);
            }
            head.append(i > 0 ? "," : "").append("{\"deck\":").append(quote(decks.get(i).getName()))
                    .append(",\"main\":").append(countsJson(main)).append('}');
        }
        return head.append("]}").toString();
    }

    /**
     * Makes seat 0 start the game, as the loser of the previous game of a match does (and Forge's AI always chooses
     * to play first). Forge lets the player who did not win the match's last game start; an outcome with no players
     * in it has no winner, so the first player in seat order, seat 0, is asked and starts. Nothing else reads it before
     * the game ends: sideboarding between games keys on the match's list of finished games, which stays empty.
     */
    private static void forceSeatZeroFirst(final Match match) throws Exception {
        final Field f = Match.class.getDeclaredField("lastOutcome");
        f.setAccessible(true);
        f.set(match, new GameOutcome(GameEndReason.Draw, Collections.<Player>emptyList()));
    }

    /**
     * Each seat's deck after sideboarding against the other seat's main deck, with Forge's own SideboardAdvisor (what
     * its AI does between games when it plays with Monte Carlo; it reads cards by their text, never by name). The
     * decks loaded from disk are cached and left untouched. {@code swaps} gets each seat's changes as "out>in".
     */
    private static List<Deck> sideboardDecks(final GameRules rules, final List<Deck> decks, final Job job,
                                             final List<List<String>> swaps) throws Exception {
        final List<RegisteredPlayer> tmpSeats = new ArrayList<>();
        for (int i = 0; i < decks.size(); i++) {
            final RegisteredPlayer rp = new RegisteredPlayer(decks.get(i));
            rp.setPlayer(createAi("Seat" + (i + 1), i < job.profiles.size() ? job.profiles.get(i) : ""));
            tmpSeats.add(rp);
        }
        // the advisor only needs a player to create card objects with
        final Game tmp = new Match(rules, tmpSeats, "mtgsim-sideboard").createGame();
        final List<Deck> out = new ArrayList<>();
        for (int i = 0; i < decks.size(); i++) {
            final Deck own = decks.get(i);
            final Deck other = decks.get(1 - i);
            final Deck copy = copyDeck(own);
            final List<String> mine = new ArrayList<>();
            final CardPool side = own.get(DeckSection.Sideboard);
            if (side != null && !side.isEmpty()) {
                Player owner = null;
                for (final Player p : tmp.getPlayers()) {
                    if (p.getRegisteredPlayer() == tmpSeats.get(i)) {
                        owner = p;
                    }
                }
                final SideboardAdvisor.Result plan = SideboardAdvisor.advise(owner, own.getMain().toFlatList(),
                        side.toFlatList(), Collections.singletonList(other.getMain().toFlatList()),
                        Collections.singletonList("Seat" + (2 - i)), SideboardAdvisor.maxSwapsFor(own.getMain().countAll()));
                for (final SideboardAdvisor.Swap swap : plan.swaps) {
                    if (copy.getMain().count(swap.out) > 0 && copy.get(DeckSection.Sideboard).count(swap.in) > 0) {
                        copy.getMain().remove(swap.out, 1);
                        copy.getMain().add(swap.in, 1);
                        copy.get(DeckSection.Sideboard).remove(swap.in, 1);
                        copy.get(DeckSection.Sideboard).add(swap.out, 1);
                        mine.add(swap.out.getName() + ">" + swap.in.getName());
                    }
                }
            }
            swaps.add(mine);
            out.add(copy);
        }
        return out;
    }

    private static String swapsJson(final List<List<String>> swaps) {
        final StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < swaps.size(); i++) {
            sb.append(i > 0 ? "," : "").append('[');
            for (int j = 0; j < swaps.get(i).size(); j++) {
                sb.append(j > 0 ? "," : "").append(quote(swaps.get(i).get(j)));
            }
            sb.append(']');
        }
        return sb.append(']').toString();
    }

    private static Deck copyDeck(final Deck deck) {
        final Deck copy = new Deck(deck.getName());
        for (final Map.Entry<PaperCard, Integer> e : deck.getMain()) {
            copy.getMain().add(e.getKey(), e.getValue());
        }
        final CardPool side = deck.get(DeckSection.Sideboard);
        final CardPool newSide = copy.getOrCreate(DeckSection.Sideboard);
        if (side != null) {
            for (final Map.Entry<PaperCard, Integer> e : side) {
                newSide.add(e.getKey(), e.getValue());
            }
        }
        return copy;
    }

    private static Deck loadDeck(final String path) {
        Deck deck = DECK_CACHE.get(path);
        if (deck == null) {
            final File file = new File(path);
            if (!file.isFile()) {
                throw new IllegalArgumentException("deck file not found: " + path);
            }
            deck = DeckSerializer.fromFile(file);
            if (deck == null) {
                throw new IllegalArgumentException("could not read deck file: " + path);
            }
            DECK_CACHE.put(path, deck);
        }
        return deck;
    }

    /**
     * Gives individual seats their own Monte Carlo setting, so the search can be switched on just
     * for the decks the plain heuristics play badly. Forge exposes this per player for its own
     * A/B tests; on versions without it the request fails rather than being silently ignored.
     */
    private static void applySeatMonteCarlo(final Game game, final List<RegisteredPlayer> seats, final List<String> modes) {
        if (modes.isEmpty()) {
            return;
        }
        for (final Player p : game.getRegisteredPlayers()) {
            final int seat = seats.indexOf(p.getRegisteredPlayer());
            final String mode = seat >= 0 && seat < modes.size() ? modes.get(seat) : "";
            if (mode.isEmpty()) {
                continue;
            }
            try {
                final Object ai = p.getController().getClass().getMethod("getAi").invoke(p.getController());
                ai.getClass().getMethod("setFlatMonteCarloOverride", Boolean.class).invoke(ai, !"off".equals(mode));
                // "fixed" is the maximum-strength search at a counted size, see applyFixedMonteCarlo
                ai.getClass().getMethod("setFlatMonteCarloMaxOverride", Boolean.class)
                        .invoke(ai, "max".equals(mode) || isCounted(mode));
            } catch (final ReflectiveOperationException e) {
                throw new IllegalArgumentException("this Forge version does not support per-player Monte Carlo settings");
            }
        }
    }

    /**
     * Seats playing "fixed" get Forge's Monte Carlo with a budget counted in rollouts instead of milliseconds
     * (mtgsim's Forge patch 0020, AiController.setFlatMonteCarloCountOnly), and the game gets an AI timeout that is
     * never reached, so nothing in the game depends on the clock and the seed replays it exactly.
     * Returns whether any seat of this game uses Monte Carlo at all.
     */
    /** "fixed" and "deep" are the counted search (Forge patch 0020), at depth 1 and DEEP_DEPTH. */
    private static boolean isCounted(final String mode) {
        return "fixed".equals(mode) || "deep".equals(mode);
    }

    private static boolean applyFixedMonteCarlo(final Game game, final List<RegisteredPlayer> seats, final Job job) {
        boolean searching = false;
        boolean fixed = false;
        for (final Player p : game.getRegisteredPlayers()) {
            final int seat = seats.indexOf(p.getRegisteredPlayer());
            final String own = seat >= 0 && seat < job.seatMonteCarlo.size() ? job.seatMonteCarlo.get(seat) : "";
            final String mode = own.isEmpty() ? job.monteCarlo : own;
            searching |= !"off".equals(mode);
            if (!isCounted(mode)) {
                continue;
            }
            if (Runtime.getRuntime().maxMemory() <= MIN_FIXED_HEAP_BYTES) {
                throw new IllegalArgumentException("Monte Carlo \"fixed\" needs a Java heap above 768 MB: below that"
                        + " Forge shrinks the search and checks free memory, and games would no longer replay");
            }
            try {
                final Object ai = p.getController().getClass().getMethod("getAi").invoke(p.getController());
                ai.getClass().getMethod("setFlatMonteCarloCountOnly", boolean.class).invoke(ai, true);
                if ("deep".equals(mode)) { // depth 1 ("fixed") is the default, so builds without the setter still play it
                    ai.getClass().getMethod("setFlatMonteCarloCountedDepth", int.class).invoke(ai, DEEP_DEPTH);
                }
            } catch (final ReflectiveOperationException e) {
                throw new IllegalArgumentException("this Forge build cannot play Monte Carlo \"" + mode + "\": it lacks (this version of) mtgsim's"
                        + " Forge patch 0020 (counted Monte Carlo); run `python3 -m mtgsim setup --build`");
            }
            fixed = true;
        }
        if (fixed) {
            game.AI_TIMEOUT = UNREACHABLE_AI_TIMEOUT_SECONDS;
        }
        return searching;
    }

    private static LobbyPlayer createAi(final String name, final String profile) throws Exception {
        if (profile == null || profile.isEmpty()) {
            return GamePlayerUtil.createAiPlayer(name, 0, 0);
        }
        if (!PROFILES.contains(profile)) {
            // Forge would quietly fall back to the AiProps defaults, which are not the Default profile.
            throw new IllegalArgumentException("unknown AI profile \"" + profile + "\" (loaded: " + PROFILES + ")");
        }
        // Per-player AI profiles are a recent Forge addition; look the overload up reflectively so
        // this driver still compiles against releases that predate it.
        try {
            final Method m = GamePlayerUtil.class.getMethod("createAiPlayer",
                    String.class, int.class, int.class, java.util.Set.class, String.class);
            return (LobbyPlayer) m.invoke(null, name, 0, 0, null, profile);
        } catch (final NoSuchMethodException e) {
            throw new IllegalArgumentException("this Forge version does not support per-player AI profiles");
        }
    }

    /** The snapshot file of one game: its header line, then one line per decision. A failure is logged, never fatal. */
    private static void writeSnapshots(final String path, final String head, final List<String> lines) {
        final File file = new File(path);
        if (file.getParentFile() != null) {
            file.getParentFile().mkdirs();
        }
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write(head);
            w.write('\n');
            for (final String line : lines) {
                w.write(line);
                w.write('\n');
            }
        } catch (final Exception e) {
            System.err.println("mtgsim: could not write snapshots to " + path + ": " + e);
        }
    }

    private static void writeGameLog(final Game game, final String path) {
        try {
            final List<GameLogEntry> entries = new ArrayList<>(game.getGameLog().getLogEntries(null));
            Collections.reverse(entries);
            final File file = new File(path);
            if (file.getParentFile() != null) {
                file.getParentFile().mkdirs();
            }
            try (PrintWriter out = new PrintWriter(file, "UTF-8")) {
                for (final GameLogEntry entry : entries) {
                    out.println(entry);
                }
            }
        } catch (final Throwable t) {
            System.err.println("mtgsim: could not write game log " + path + ": " + t);
        }
    }

    // --------------------------------------------------------- event tracker

    /**
     * Listens on the game's event bus and records, per seat, which cards were seen and played, plus
     * the misplay signals defined in mtgsim/bridge/AGENTS.md: cards left in hand, castable cards that
     * sat idle, what removal was pointed at and the counterspell windows that went unused.
     *
     * Handlers run synchronously on the game thread, so everything here must leave the game exactly
     * as it found it: it only reads state and never touches MyRandom or the AI's memory. That rules
     * out the AI's own payment test (ComputerUtilMana.canPayManaCost can roll MyRandom and writes AI
     * memory), so mana availability is worked out here from the untapped sources. Spell abilities
     * the engine has not yet given an activating player are skipped rather than given one.
     */
    public static final class Tracker {
        /** A removal target worth less than this share of the best legal opposing target is "poor". */
        static final double POOR_TARGET = 2.0 / 3.0;
        private static final int ANY_COLOR = ManaAtom.ALL_MANA_COLORS;
        private static final int COLORLESS = ManaAtom.COLORLESS;

        private final Game game;
        private final Map<Integer, Integer> seatByPlayerId = new HashMap<>();
        final List<Map<String, Integer>> opening = new ArrayList<>();
        final List<Map<String, Integer>> drawn = new ArrayList<>();
        final List<Map<String, Integer>> played = new ArrayList<>();
        // Misplay signals, per seat and card name.
        final List<Map<String, Integer>> idleOwn = new ArrayList<>();
        final List<Map<String, Integer>> idleOpp = new ArrayList<>();
        /** passed windows, highest mana value let through, casts, spells targeted, their total mana value */
        final List<Map<String, int[]>> counter = new ArrayList<>();
        /** casts at permanents, casts hitting the caster's own permanent, poor casts, summed target quality */
        final List<Map<String, double[]>> removal = new ArrayList<>();
        final List<Map<String, Set<String>>> roles = new ArrayList<>();
        final List<Map<String, Integer>> endHand = new ArrayList<>();
        final int[] endHandLands;
        private final List<Window> windows = new ArrayList<>();
        private int checkpointTurn = -1;
        private boolean finished = false;
        private int errors = 0;
        private int unknownActivator = 0;
        private final Set<String> skippedNames = new TreeSet<>();
        volatile int firstSeat = -1;
        volatile int lastTurn = 0;
        private boolean started = false;

        /** A spell an opponent cast while this seat held a counterspell it could have cast in response. */
        private static final class Window {
            final int spellId;
            final int seat;
            final int cardId;
            final String name;
            final int manaValue;

            Window(final int spellId, final int seat, final int cardId, final String name, final int manaValue) {
                this.spellId = spellId;
                this.seat = seat;
                this.cardId = cardId;
                this.name = name;
                this.manaValue = manaValue;
            }
        }

        /** One mana an untapped source could make now; mana with a spending rule only counts where it applies. */
        private static final class Unit {
            int freeMask;
            final List<AbilityManaPart> restrictedParts = new ArrayList<>();
            final List<Integer> restrictedMasks = new ArrayList<>();
            /** The source's name and the spending rule of each restricted part (for the snapshots). */
            String source;
            final List<String> rules = new ArrayList<>();

            void addRestricted(final AbilityManaPart part, final int mask, final String rule) {
                restrictedParts.add(part);
                restrictedMasks.add(mask);
                if (!rules.contains(rule)) {
                    rules.add(rule);
                }
            }

            int maskFor(final SpellAbility sa) {
                int mask = freeMask;
                for (int i = 0; i < restrictedParts.size(); i++) {
                    final int extra = restrictedMasks.get(i);
                    if ((mask | extra) != mask && restrictedParts.get(i).meetsManaRestrictions(sa)) {
                        mask |= extra;
                    }
                }
                return mask;
            }
        }

        Tracker(final Game game, final List<RegisteredPlayer> seats) {
            this.game = game;
            for (final Player p : game.getRegisteredPlayers()) {
                seatByPlayerId.put(p.getId(), seats.indexOf(p.getRegisteredPlayer()));
            }
            for (int i = 0; i < seats.size(); i++) {
                opening.add(new TreeMap<>());
                drawn.add(new TreeMap<>());
                played.add(new TreeMap<>());
                idleOwn.add(new TreeMap<>());
                idleOpp.add(new TreeMap<>());
                counter.add(new TreeMap<>());
                removal.add(new TreeMap<>());
                roles.add(new TreeMap<>());
                endHand.add(new TreeMap<>());
            }
            endHandLands = new int[seats.size()];
        }

        int lifeOf(final int seat) {
            for (final Player p : game.getRegisteredPlayers()) {
                final Integer s = seatByPlayerId.get(p.getId());
                if (s != null && s == seat) {
                    return p.getLife();
                }
            }
            return 0;
        }

        @Subscribe
        public void receive(final GameEvent event) {
            // Tracking must never be able to break a game, so nothing may escape from here.
            try {
                if (event instanceof GameEventTurnBegan) {
                    onTurnBegan((GameEventTurnBegan) event);
                } else if (event instanceof GameEventCardChangeZone) {
                    onZoneChange((GameEventCardChangeZone) event);
                } else if (event instanceof GameEventSpellAbilityCast) {
                    onCast((GameEventSpellAbilityCast) event);
                } else if (event instanceof GameEventLandPlayed) {
                    final GameEventLandPlayed lp = (GameEventLandPlayed) event;
                    count(played, seatOf(lp.player()), lp.land());
                    if (snaps != null) {
                        guarded(() -> snapLand(seatOf(lp.player()), lp.land()));
                    }
                    if (pilot != null && lp.land() != null) {
                        guarded(() -> {
                            final Card c = game.findById(lp.land().getId());
                            pilot.onLand(seatOf(lp.player()), c != null ? nameOf(c) : lp.land().getName());
                        });
                    }
                } else if (event instanceof GameEventTurnPhase) {
                    onPhase((GameEventTurnPhase) event);
                } else if (event instanceof GameEventSpellResolved) {
                    onResolved((GameEventSpellResolved) event);
                } else if (snaps != null && event instanceof GameEventMulligan) {
                    onMulligan((GameEventMulligan) event);
                } else if (snaps != null && event instanceof GameEventAttackersDeclared) {
                    onAttackersDeclared((GameEventAttackersDeclared) event);
                } else if (snaps != null && event instanceof GameEventBlockersDeclared) {
                    onBlockersDeclared((GameEventBlockersDeclared) event);
                }
            } catch (final Throwable t) {
                ignored(t);
            }
        }

        private void ignored(final Throwable t) {
            errors++;
            if (errors <= 5) {
                System.err.println("mtgsim: tracker ignored " + t
                        + (t.getStackTrace().length > 0 ? " at " + t.getStackTrace()[0] : ""));
            }
        }

        private void guarded(final Runnable step) {
            try {
                step.run();
            } catch (final Throwable t) {
                ignored(t);
            }
        }

        private void onTurnBegan(final GameEventTurnBegan event) {
            lastTurn = Math.max(lastTurn, event.turnNumber());
            if (snaps != null) {
                guarded(() -> snapTurnBegan(event));
            }
            // The stack is empty between turns, so a spell still waiting here was countered or removed.
            windows.clear();
            if (started) {
                return;
            }
            // The first turn begins after mulligans, so hands are the kept opening hands.
            started = true;
            firstSeat = seatOf(event.turnOwner());
            for (final Player p : game.getRegisteredPlayers()) {
                final int seat = seatOfPlayer(p);
                if (seat < 0) {
                    continue;
                }
                for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                    opening.get(seat).merge(nameOf(c), 1, Integer::sum);
                    noteRoles(seat, c);
                }
            }
        }

        private void onZoneChange(final GameEventCardChangeZone event) {
            if (snaps != null && !started) {
                guarded(() -> snapPregameMove(event));
            }
            if (snaps != null && started && pendingDraw >= 0) {
                guarded(() -> snapDrawn(event));
            }
            if (snaps != null && started) {
                guarded(() -> noteMove(event));
            }
            if (!started || event.from() == null || event.to() == null) {
                return;
            }
            if (event.to().zoneType() != ZoneType.Hand || event.from().zoneType() != ZoneType.Library) {
                return;
            }
            final int seat = seatOf(event.to().player());
            count(drawn, seat, event.card());
            if (seat >= 0 && event.card() != null) {
                noteRoles(seat, game.findById(event.card().getId()));
            }
        }

        private void onCast(final GameEventSpellAbilityCast event) {
            final StackItemView item = event.si();
            if (snaps != null && item != null && (item.isAbility() || item.isTrigger())) {
                guarded(() -> noteTurnAbility(item));
            }
            if (item == null || item.isAbility() || item.isTrigger()) {
                return;
            }
            final int seat = seatOf(item.getActivatingPlayer());
            count(played, seat, item.getSourceCard());
            if (seat < 0 || event.sa() == null) {
                return;
            }
            final SpellAbility sa = findOnStack(event.sa().getId());
            if (sa == null || !sa.isSpell() || sa.isCopied() || sa.getHostCard() == null || sa.getActivatingPlayer() == null) {
                return;
            }
            final Card host = sa.getHostCard();
            final Player caster = sa.getActivatingPlayer();
            final String name = nameOf(host);
            noteRoles(seat, host);
            guarded(() -> recordCounterCast(seat, name, sa));
            guarded(() -> recordRemovalTargets(seat, name, sa, caster));
            guarded(() -> openCounterWindows(sa, caster));
            if (snaps != null) {
                guarded(() -> snapCast(seat, name, sa));
            }
            if (pilot != null) {
                guarded(() -> pilot.onCast(seat, name, sa));
            }
        }

        /** Once per turn, when the cleanup step begins: which cards could still have been cast. */
        private void onPhase(final GameEventTurnPhase event) {
            if (pilot != null) {
                guarded(() -> pilot.closeOut(event.phase(), false));
            }
            if (snaps != null) {
                guarded(() -> snapPhase(event));
            }
            if (!started || event.phase() != PhaseType.CLEANUP) {
                return;
            }
            final int turn = game.getPhaseHandler().getTurn();
            if (turn == checkpointTurn) {
                return; // a repeated cleanup step
            }
            checkpointTurn = turn;
            final Player active = game.getPhaseHandler().getPlayerTurn();
            for (final Player p : game.getRegisteredPlayers()) {
                final int seat = seatOfPlayer(p);
                if (seat >= 0 && p.isInGame()) {
                    recordIdle(p, seat, p == active);
                }
            }
        }

        private void onResolved(final GameEventSpellResolved event) {
            if (snaps != null && event.spell() != null) {
                guarded(() -> snapResolved(event.spell().getId(), event.hasFizzled()));
                if (!event.hasFizzled()) {
                    guarded(() -> noteReveal(findOnStack(event.spell().getId())));
                }
            }
            if (event.spell() == null || windows.isEmpty()) {
                return;
            }
            final int id = event.spell().getId();
            for (int i = windows.size() - 1; i >= 0; i--) {
                final Window w = windows.get(i);
                if (w.spellId != id) {
                    continue;
                }
                windows.remove(i);
                if (event.hasFizzled()) {
                    continue;
                }
                final Card c = game.findById(w.cardId);
                if (c == null || !c.isInZone(ZoneType.Hand)) {
                    continue; // cast or otherwise gone before the spell resolved
                }
                final int[] rec = counterRecord(w.seat, w.name);
                rec[0]++;
                rec[1] = Math.max(rec[1], w.manaValue);
            }
        }

        /** Hand contents at the end of the game; called once from the driver thread after the game stopped. */
        void finish() {
            if (finished) {
                return;
            }
            finished = true;
            try {
                for (final Player p : game.getRegisteredPlayers()) {
                    final int seat = seatOfPlayer(p);
                    if (seat < 0) {
                        continue;
                    }
                    for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                        if (c.isLand()) {
                            endHandLands[seat]++;
                        } else {
                            endHand.get(seat).merge(nameOf(c), 1, Integer::sum);
                            noteRoles(seat, c);
                        }
                    }
                }
            } catch (final Throwable t) {
                ignored(t);
            }
            if (snaps != null) {
                guarded(this::snapFinish);
            }
            if (errors > 0 || unknownActivator > 0) {
                System.err.println("mtgsim: tracker: " + errors + " ignored errors, " + unknownActivator
                        + " castability checks skipped (no activating player: " + String.join(", ", skippedNames) + ")");
            }
        }

        // ------------------------------------------------------ misplay signals

        private void recordIdle(final Player p, final int seat, final boolean ownTurn) {
            final List<Unit> units = manaUnits(p);
            final Set<String> idle = new TreeSet<>();
            for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                try {
                    if (c.isLand()) {
                        continue;
                    }
                    noteRoles(seat, c);
                    final String name = nameOf(c);
                    // On the opponent's turn only instant-speed cards could have been cast.
                    if (!idle.contains(name) && castableNow(p, c, units, !ownTurn)) {
                        idle.add(name);
                    }
                } catch (final Throwable t) {
                    ignored(t);
                }
            }
            final Map<String, Integer> target = (ownTurn ? idleOwn : idleOpp).get(seat);
            for (final String name : idle) {
                target.merge(name, 1, Integer::sum);
            }
        }

        private boolean castableNow(final Player p, final Card c, final List<Unit> units, final boolean instantSpeed) {
            if (c.getType().isLegendary() && controlsNamed(p, nameOf(c))) {
                return false; // a second copy would only be lost to the legend rule
            }
            for (final SpellAbility sa : spellsOf(c)) {
                if (sa.getActivatingPlayer() != p) {
                    unknownActivator++;
                    if (skippedNames.size() < 8) {
                        skippedNames.add(nameOf(c));
                    }
                    continue;
                }
                if (instantSpeed && !sa.withFlash(c, p)) {
                    continue;
                }
                if (payableNow(p, c, sa, units) && targetsAvailable(sa)) {
                    return true;
                }
            }
            return false;
        }

        /** Casting restrictions (timing aside), additional costs and the mana cost, with X = 0. */
        private boolean payableNow(final Player p, final Card c, final SpellAbility sa, final List<Unit> units) {
            if (c.isPhasedOut() || c.isUsedToPay()) {
                return false;
            }
            final Cost cost = sa.getPayCosts();
            if (cost == null) {
                return false;
            }
            final ManaCost mana = cost.getTotalMana();
            if (mana == null || mana.isNoCost()) {
                return false;
            }
            final SpellAbilityRestriction r = sa.getRestrictions();
            if (r != null && (!r.checkActivatorRestrictions(c, sa) || !r.checkZoneRestrictions(c, sa)
                    || !r.checkOtherRestrictions(c, sa, p))) {
                return false;
            }
            if (!sa.checkRestrictions(c, p)) {
                return false;
            }
            for (final CostPart part : cost.getCostParts()) {
                if (!(part instanceof CostPartMana) && !part.canPay(sa, p, false)) {
                    return false;
                }
            }
            if (sa.getApi() == ApiType.Charm && (c.hasKeyword(Keyword.SPREE) || c.hasKeyword(Keyword.TIERED))) {
                return modeCostPayable(units, mana, p, sa);
            }
            return canPayMana(units, adjustedMana(c, sa, mana), p, sa);
        }

        // Forge's own requirement test and reduction step (CostAdjustment, private): both only read the game.
        private static final Method COST_REQUIREMENT = costMethod("checkRequirement", SpellAbility.class, StaticAbility.class);
        private static final Method COST_REDUCE = costMethod("applyReduceCostAbility", StaticAbility.class, SpellAbility.class,
                ManaCostBeingPaid.class, int.class);

        private static Method costMethod(final String name, final Class<?>... args) {
            try {
                final Method m = CostAdjustment.class.getDeclaredMethod(name, args);
                m.setAccessible(true);
                return m;
            } catch (final Throwable t) {
                System.err.println("mtgsim: tracker: CostAdjustment." + name + " not found; cost changes ignored (" + t + ")");
                return null;
            }
        }

        /**
         * The mana cost after the cost changes Forge would apply when the spell is cast now, with X = 1:
         * the spell's own RaiseCost$ / ReduceCost$, and the RaiseCost and ReduceCost static abilities of
         * cards on the battlefield, the stack and in the command zone, plus the card's own (for "this spell
         * costs {1} less ..."), checked with Forge's own requirement test (CostAdjustment.checkRequirement).
         * Mirrors CostAdjustment.adjust without its choices and state changes: left out are reductions the
         * player chooses the size of (UpTo$), raises that are not pure mana or whose size depends on the
         * chosen modes or targets (Escalate, Strive; Spree and Tiered are added by modeCostPayable), statics
         * that depend on the spell's targets (no targets are chosen yet, so ValidTarget$ never matches), set
         * costs (Trinisphere), face-down casts, and convoke, improvise, delve, emerge, offering and assist.
         */
        private ManaCost adjustedMana(final Card c, final SpellAbility sa, final ManaCost printed) {
            if (COST_REQUIREMENT == null || COST_REDUCE == null || sa.isCastFaceDown()) {
                return printed;
            }
            try {
                final ManaCostBeingPaid m = new ManaCostBeingPaid(ManaCost.ZERO);
                int x = 0;
                for (final ManaCostShard shard : printed) {
                    if (shard == ManaCostShard.X) {
                        x++;
                    } else {
                        m.increaseShard(shard, 1);
                    }
                }
                m.increaseGenericMana(printed.getGenericCost() + x);
                final List<Card> sources = new ArrayList<>();
                for (final ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Stack, ZoneType.Command}) {
                    for (final Card s : game.getCardsIn(z)) {
                        sources.add(s);
                    }
                }
                if (!sources.contains(c)) {
                    sources.add(c);
                }
                // Raises first, as Forge adds them to the Cost before the mana is paid.
                if (sa.hasParam("RaiseCost")) {
                    final String raise = sa.getParam("RaiseCost");
                    if (sa.hasSVar(raise)) {
                        m.increaseGenericMana(AbilityUtils.calculateAmount(c, raise, sa));
                    } else {
                        addPureMana(m, raise, 1);
                    }
                }
                for (final Card s : sources) {
                    for (final StaticAbility st : s.getStaticAbilities()) {
                        if (st.checkMode(StaticAbilityMode.RaiseCost) && sameFace(s, c, st, sa) && meets(sa, st)) {
                            final int count = raiseCount(st, sa, printed);
                            if (count > 0) {
                                addPureMana(m, st.getParamOrDefault("Cost", "1"), count);
                            }
                        }
                    }
                }
                int sumGeneric = 0;
                if (sa.hasParam("ReduceCost")) {
                    final String cst = sa.getParam("ReduceCost");
                    final String amt = sa.getParamOrDefault("ReduceAmount", cst);
                    final int num = AbilityUtils.calculateAmount(c, amt, sa);
                    if (sa.hasParam("ReduceAmount") && num > 0) {
                        m.subtractManaCost(new ManaCost(new forge.card.mana.ManaCostParser(String.join(" ", java.util.Collections.nCopies(num, cst)))));
                    } else {
                        sumGeneric += num;
                    }
                }
                for (final Card s : sources) {
                    for (final StaticAbility st : s.getStaticAbilities()) {
                        if (st.checkMode(StaticAbilityMode.ReduceCost) && !st.hasParam("UpTo") && sameFace(s, c, st, sa)
                                && meets(sa, st)) {
                            sumGeneric += (Integer) COST_REDUCE.invoke(null, st, sa, m, sumGeneric);
                        }
                    }
                }
                m.decreaseGenericMana(sumGeneric);
                return m.toManaCost();
            } catch (final Throwable t) {
                ignored(t);
                return printed;
            }
        }

        /**
         * The card's own statics apply only to a spell of the face they are on: Forge casts an adventure or the
         * back of a modal card with the card switched to that face, so Hearth Elemental's discount is not Stoke
         * Genius's.
         */
        private static boolean sameFace(final Card source, final Card c, final StaticAbility st, final SpellAbility sa) {
            return source != c || st.getCardStateName() == sa.getCardStateName();
        }

        private static boolean meets(final SpellAbility sa, final StaticAbility st) throws Exception {
            return (Boolean) COST_REQUIREMENT.invoke(null, sa, st);
        }

        /** How many times a RaiseCost static adds its Cost$ (CostAdjustment.applyRaiseCostAbility); 0 when left out. */
        private static int raiseCount(final StaticAbility st, final SpellAbility sa, final ManaCost printed) {
            if (st.hasParam("ForEachShard")) {
                final byte atom = ManaAtom.fromName(st.getParam("ForEachShard").toLowerCase());
                int count = 0;
                for (final ManaCostShard shard : printed) {
                    if ((shard.getColorMask() & atom) != 0) {
                        count++;
                    }
                }
                return count;
            }
            if (!st.hasParam("Amount")) {
                return 1;
            }
            final String amount = st.getParam("Amount");
            switch (amount) {
                case "Escalate": case "Strive": case "Spree": case "Tiered":
                    return 0;
                default:
                    break;
            }
            if (amount.matches("\\d+")) {
                return Integer.parseInt(amount);
            }
            if (st.hasParam("Relative")) {
                return AbilityUtils.calculateAmount(st.getHostCard(), st.hasSVar(amount) ? st.getSVar(amount) : amount, sa);
            }
            return AbilityUtils.calculateAmount(st.getHostCard(), amount, st);
        }

        /** Adds count times a cost that is only mana; a cost with other parts (sacrifice, life ...) is left out. */
        private static void addPureMana(final ManaCostBeingPaid m, final String cost, final int count) {
            final Cost parsed = new Cost(cost, false);
            for (final CostPart part : parsed.getCostParts()) {
                if (!(part instanceof CostPartMana)) {
                    return;
                }
            }
            final ManaCost mana = parsed.getTotalMana();
            if (mana == null) {
                return;
            }
            for (int i = 0; i < count; i++) {
                m.addManaCost(mana);
            }
        }

        /**
         * Spree and Tiered: the printed cost plus at least one mode's additional cost ("ModeCost$", which Forge
         * adds as a cost raise when the spell is cast), for a mode whose required targets exist.
         */
        private boolean modeCostPayable(final List<Unit> units, final ManaCost base, final Player p, final SpellAbility sa) {
            final List<AbilitySub> choices = sa.getAdditionalAbilityList("Choices");
            if (choices == null) {
                return false;
            }
            for (final AbilitySub choice : choices) {
                ManaCost total = base;
                for (SpellAbility s = choice; s != null; s = s.getSubAbility()) {
                    if (s.hasParam("ModeCost")) {
                        final ManaCost extra = new Cost(s.getParam("ModeCost"), false).getTotalMana();
                        if (extra != null) {
                            total = ManaCost.combine(total, extra);
                        }
                    }
                }
                if (canPayMana(units, adjustedMana(sa.getHostCard(), sa, total), p, sa) && chainTargetsAvailable(choice)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean controlsNamed(final Player p, final String name) {
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (name.equals(nameOf(c))) {
                    return true;
                }
            }
            return false;
        }

        private boolean targetsAvailable(final SpellAbility sa) {
            if (sa.getApi() == ApiType.Charm) {
                final List<AbilitySub> choices = sa.getAdditionalAbilityList("Choices");
                if (choices == null || choices.isEmpty()) {
                    return true;
                }
                for (final AbilitySub choice : choices) {
                    if (chainTargetsAvailable(choice)) {
                        return true;
                    }
                }
                return false;
            }
            return chainTargetsAvailable(sa);
        }

        /** Required targets exist; a harmful effect also needs an opposing target, even when its targets are optional. */
        private boolean chainTargetsAvailable(final SpellAbility first) {
            for (SpellAbility s = first; s != null; s = s.getSubAbility()) {
                if (!s.usesTargeting() || (s != first && isConditional(s))) {
                    continue;
                }
                final TargetRestrictions tr = s.getTargetRestrictions();
                final boolean harmful = isHarmful(s);
                if ((harmful || tr.getMinTargets(s.getHostCard(), s) > 0) && !hasCandidate(s, tr, harmful)) {
                    return false;
                }
            }
            return true;
        }

        private boolean hasCandidate(final SpellAbility s, final TargetRestrictions tr, final boolean opposingOnly) {
            final Player me = s.getActivatingPlayer();
            for (final Player pl : game.getPlayers()) {
                if ((!opposingOnly || pl.isOpponentOf(me)) && s.canTarget(pl)) {
                    return true;
                }
            }
            for (final Card c : game.getCardsIn(tr.getZone())) {
                if ((!opposingOnly || (c.getController() != null && c.getController().isOpponentOf(me))) && s.canTarget(c)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isConditional(final SpellAbility s) {
            for (final String key : s.getMapParams().keySet()) {
                if (key.startsWith("Condition") || "OptionalDecider".equals(key)) {
                    return true;
                }
            }
            return false;
        }

        private void openCounterWindows(final SpellAbility spell, final Player caster) {
            final int manaValue = spell.getHostCard().getCMC();
            for (final Player p : game.getRegisteredPlayers()) {
                final int seat = seatOfPlayer(p);
                if (seat < 0 || p == caster || !p.isInGame() || !p.isOpponentOf(caster)) {
                    continue;
                }
                List<Unit> units = null;
                final Set<String> done = new TreeSet<>();
                for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                    try {
                        final String name = nameOf(c);
                        if (c.isLand() || done.contains(name)) {
                            continue;
                        }
                        for (final SpellAbility csa : spellsOf(c)) {
                            if (csa.getActivatingPlayer() != p || !csa.withFlash(c, p) || !canCounter(csa, spell)) {
                                continue;
                            }
                            if (units == null) {
                                units = manaUnits(p);
                            }
                            if (payableNow(p, c, csa, units)) {
                                done.add(name);
                                windows.add(new Window(spell.getId(), seat, c.getId(), name, manaValue));
                                break;
                            }
                        }
                    } catch (final Throwable t) {
                        ignored(t);
                    }
                }
                if (snaps != null && !done.isEmpty()) {
                    final Set<String> counters = done;
                    guarded(() -> snapCounterWindow(p, seat, spell, counters));
                }
            }
        }

        /** Whether this spell, or one of its modes if it is a charm, could counter the spell on the stack. */
        private static boolean canCounter(final SpellAbility csa, final SpellAbility spell) {
            final List<SpellAbility> modes = new ArrayList<>();
            if (csa.getApi() == ApiType.Counter) {
                modes.add(csa);
            } else if (csa.getApi() == ApiType.Charm) {
                final List<AbilitySub> choices = csa.getAdditionalAbilityList("Choices");
                if (choices != null) {
                    modes.addAll(choices);
                }
            }
            for (final SpellAbility mode : modes) {
                if (mode.getApi() == ApiType.Counter && mode.usesTargeting() && mode.getActivatingPlayer() != null
                        && mode.canTargetSpellAbility(spell) && spell.isCounterableBy(mode)) {
                    return true;
                }
            }
            return false;
        }

        private void recordCounterCast(final int seat, final String name, final SpellAbility sa) {
            boolean counters = false;
            int targets = 0;
            int manaValue = 0;
            for (final SpellAbility s : chainOf(sa)) {
                if (s.getApi() != ApiType.Counter) {
                    continue;
                }
                counters = true;
                for (final SpellAbility t : s.getTargets().getTargetSpells()) {
                    targets++;
                    if (t.getHostCard() != null) {
                        manaValue += t.getHostCard().getCMC();
                    }
                }
            }
            if (counters) {
                final int[] rec = counterRecord(seat, name);
                rec[2]++;
                rec[3] += targets;
                rec[4] += manaValue;
            }
        }

        private int[] counterRecord(final int seat, final String name) {
            return counter.get(seat).computeIfAbsent(name, k -> new int[5]);
        }

        /**
         * For a spell with a harmful targeted effect on permanents: how its targets compare with the
         * best legal opposing targets it could have killed instead, and whether it hit its caster's own.
         */
        private void recordRemovalTargets(final int seat, final String name, final SpellAbility sa, final Player caster) {
            final List<SpellAbility> chain = chainOf(sa);
            if (isBlink(chain)) {
                return;
            }
            boolean any = false;
            boolean own = false;
            double quality = 0;
            int compared = 0;
            for (final SpellAbility s : chain) {
                if (!s.usesTargeting() || !isHarmful(s)) {
                    continue;
                }
                final List<Card> theirs = new ArrayList<>();
                boolean mine = false;
                for (final Card t : s.getTargets().getTargetCards()) {
                    if (!t.isInZone(ZoneType.Battlefield)) {
                        continue;
                    }
                    if (t.getController() == caster) {
                        mine = true;
                    } else {
                        theirs.add(t);
                    }
                }
                // A fight needs one of your own creatures; that half is not a misplay.
                if (s.getApi() == ApiType.Fight) {
                    mine = false;
                }
                if (!mine && theirs.isEmpty()) {
                    continue;
                }
                any = true;
                own |= mine;
                compared++;
                if (!theirs.isEmpty()) {
                    quality += targetQuality(s, caster, theirs);
                }
            }
            if (!any) {
                return;
            }
            final double q = quality / compared;
            final double[] rec = removal.get(seat).computeIfAbsent(name, k -> new double[4]);
            rec[0] += 1;
            rec[1] += own ? 1 : 0;
            rec[2] += own || q < POOR_TARGET ? 1 : 0;
            rec[3] += q;
        }

        /** Value of the chosen targets over the value of the best ones the effect could have killed (at most 1). */
        private double targetQuality(final SpellAbility s, final Player caster, final List<Card> chosen) {
            final boolean creatures = chosen.get(0).isCreature();
            final List<Double> picked = new ArrayList<>();
            for (final Card t : chosen) {
                if (t.isCreature() == creatures) {
                    picked.add(valueOf(t));
                }
            }
            final List<Double> options = new ArrayList<>(picked);
            for (final Card c : game.getCardsIn(ZoneType.Battlefield)) {
                if (c.isCreature() != creatures || chosen.contains(c)) {
                    continue;
                }
                final Player controller = c.getController();
                if (controller == null || controller == caster || !controller.isOpponentOf(caster)) {
                    continue;
                }
                if (s.canTarget(c) && wouldKill(s, c)) {
                    options.add(valueOf(c));
                }
            }
            options.sort(Collections.reverseOrder());
            double ideal = 0;
            double got = 0;
            for (int i = 0; i < picked.size(); i++) {
                ideal += options.get(i);
                got += picked.get(i);
            }
            return ideal <= 0 ? 1.0 : Math.min(1.0, got / ideal);
        }

        private static double valueOf(final Card c) {
            // Forge's own creature score; other permanents by mana value.
            return c.isCreature() ? ComputerUtilCard.evaluateCreature(c) : c.getCMC() + 1.0;
        }

        private static boolean wouldKill(final SpellAbility s, final Card c) {
            final ApiType api = s.getApi();
            if (api == ApiType.Destroy) {
                return !c.hasKeyword(Keyword.INDESTRUCTIBLE);
            }
            Integer amount = null;
            if (api == ApiType.DealDamage) {
                amount = intParam(s, "NumDmg", null);
            } else if (api == ApiType.Pump) {
                final Integer def = intParam(s, "NumDef", null);
                amount = def == null ? null : -def;
            } else if (api == ApiType.PutCounter) {
                amount = intParam(s, "CounterNum", 1);
            }
            if (amount == null) {
                return true;
            }
            if (c.isCreature()) {
                return c.getNetToughness() - c.getDamage() <= amount;
            }
            if (c.isPlaneswalker() && api == ApiType.DealDamage) {
                return c.getCurrentLoyalty() <= amount;
            }
            return true;
        }

        private static Integer intParam(final SpellAbility s, final String key, final Integer fallback) {
            final String value = s.getParam(key);
            if (value == null) {
                return fallback;
            }
            try {
                return Integer.parseInt(value.trim());
            } catch (final NumberFormatException e) {
                return null; // X or a computed amount
            }
        }

        /**
         * Destroy, exile/bounce from the battlefield, damage, -X/-X, -1/-1 counters, fight, steal; not
         * when it can only target your own permanents (saving a creature by bouncing it, for one).
         */
        private static boolean isHarmful(final SpellAbility s) {
            final ApiType api = s.getApi();
            if (api == null || (s.usesTargeting() && ownTargetsOnly(s.getTargetRestrictions()))) {
                return false;
            }
            switch (api) {
                case Destroy:
                case DealDamage:
                case Fight:
                case GainControl:
                    return true;
                case ChangeZone:
                    return s.getParamOrDefault("Origin", "").contains("Battlefield")
                            && !s.getParamOrDefault("Destination", "").contains("Battlefield");
                case Pump:
                    return s.getParamOrDefault("NumDef", "").trim().startsWith("-");
                case PutCounter:
                    return "M1M1".equals(s.getParamOrDefault("CounterType", ""));
                default:
                    return false;
            }
        }

        private static boolean ownTargetsOnly(final TargetRestrictions tr) {
            final String[] valid = tr.getValidTgts();
            if (valid == null || valid.length == 0) {
                return false;
            }
            for (final String v : valid) {
                if (!v.contains("YouCtrl") && !v.contains("YouOwn")) {
                    return false;
                }
            }
            return true;
        }

        /** Exile-and-return effects (flicker) only look like removal. */
        private static boolean isBlink(final List<SpellAbility> chain) {
            for (final SpellAbility s : chain) {
                final ApiType api = s.getApi();
                if (api == ApiType.DelayedTrigger) {
                    return true;
                }
                if (api == ApiType.ChangeZone && s.getParamOrDefault("Destination", "").contains("Battlefield")
                        && s.getParamOrDefault("Origin", "").contains("Exile")) {
                    return true;
                }
            }
            return false;
        }

        private void noteRoles(final int seat, final Card c) {
            if (seat < 0 || c == null) {
                return;
            }
            final String name = nameOf(c);
            final Map<String, Set<String>> known = roles.get(seat);
            if (name == null || known.containsKey(name)) {
                return;
            }
            final Set<String> tags = new TreeSet<>();
            known.put(name, tags);
            try {
                if (c.isLand()) {
                    tags.add("land");
                }
                if (c.isCreature()) {
                    tags.add("creature");
                }
                if (c.isInstant() || c.hasKeyword(Keyword.FLASH)) {
                    tags.add("instant");
                }
                for (final SpellAbility sa : spellsOf(c)) {
                    final List<List<SpellAbility>> modes = new ArrayList<>();
                    if (sa.getApi() == ApiType.Charm) {
                        final List<AbilitySub> choices = sa.getAdditionalAbilityList("Choices");
                        if (choices != null) {
                            for (final AbilitySub choice : choices) {
                                modes.add(chainOf(choice));
                            }
                        }
                    } else {
                        modes.add(chainOf(sa));
                    }
                    for (final List<SpellAbility> chain : modes) {
                        tagEffects(chain, tags);
                    }
                }
            } catch (final Throwable t) {
                ignored(t);
            }
        }

        private static void tagEffects(final List<SpellAbility> chain, final Set<String> tags) {
            final boolean blink = isBlink(chain);
            for (final SpellAbility s : chain) {
                final ApiType api = s.getApi();
                if (api == null) {
                    continue;
                }
                if (api == ApiType.Counter) {
                    tags.add("counter");
                } else if (!blink && s.usesTargeting() && isHarmful(s)
                        && s.getTargetRestrictions().getZone().contains(ZoneType.Battlefield)) {
                    tags.add("removal");
                } else if (api == ApiType.DestroyAll || api == ApiType.DamageAll || api == ApiType.SacrificeAll
                        || (api == ApiType.ChangeZoneAll && s.getParamOrDefault("Origin", "").contains("Battlefield")
                            && !s.getParamOrDefault("Destination", "").contains("Battlefield"))
                        || (api == ApiType.PumpAll && s.getParamOrDefault("NumDef", "").trim().startsWith("-"))
                        || (api == ApiType.PutCounterAll && "M1M1".equals(s.getParamOrDefault("CounterType", "")))) {
                    tags.add("sweeper");
                } else if (api == ApiType.Sacrifice
                        && (s.usesTargeting() || s.getParamOrDefault("Defined", "").contains("Opp"))) {
                    tags.add("edict");
                }
            }
        }

        // ------------------------------------------------------------ mana

        /** The mana the player's untapped sources could make right now, one entry per mana. */
        private static List<Unit> manaUnits(final Player p) {
            final List<Unit> units = new ArrayList<>();
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (c.isPhasedOut()) {
                    continue;
                }
                Unit single = null; // a source making one mana: any of its abilities, one use
                int[] multi = null; // otherwise its biggest ability
                AbilityManaPart multiRule = null;
                String multiRuleText = null;
                for (final SpellAbility ma : c.getManaAbilities()) {
                    final AbilityManaPart part = ma.getManaPart();
                    if (part == null || !freeToActivate(ma, c)) {
                        continue;
                    }
                    final int[] made = produced(ma, part);
                    if (made.length == 0) {
                        continue;
                    }
                    final boolean restricted = !isEmpty(part.getManaRestrictions()) || !isEmpty(part.getExtraManaRestriction());
                    if (made.length == 1) {
                        if (single == null) {
                            single = new Unit();
                        }
                        if (restricted) {
                            single.addRestricted(part, made[0], spendRule(ma, part));
                        } else {
                            single.freeMask |= made[0];
                        }
                    } else if (multi == null || made.length > multi.length) {
                        multi = made;
                        multiRule = restricted ? part : null;
                        multiRuleText = restricted ? spendRule(ma, part) : null;
                    }
                }
                if (multi != null) {
                    for (final int mask : multi) {
                        final Unit u = new Unit();
                        u.source = c.isFaceDown() ? "face-down permanent" : nameOf(c);
                        if (multiRule == null) {
                            u.freeMask = mask;
                        } else {
                            u.addRestricted(multiRule, mask, multiRuleText);
                        }
                        units.add(u);
                    }
                } else if (single != null) {
                    single.source = c.isFaceDown() ? "face-down permanent" : nameOf(c);
                    units.add(single);
                }
            }
            return units;
        }

        /** The ability's "Spend this mana only ..." sentence, else Forge's restriction text. */
        private static String spendRule(final SpellAbility ma, final AbilityManaPart part) {
            final String text = ma.getParamOrDefault("SpellDescription", "");
            final int at = text.indexOf("Spend this mana only");
            if (at >= 0) {
                final int end = text.indexOf('.', at);
                return text.substring(at, end < 0 ? text.length() : end + 1);
            }
            final String r = !isEmpty(part.getManaRestrictions()) ? part.getManaRestrictions() : part.getExtraManaRestriction();
            return "restricted: " + r;
        }

        private static boolean isEmpty(final String s) {
            return s == null || s.isEmpty();
        }

        /** Only free sources count: a tap (no summoning sickness), sacrificing itself, or life. */
        private static boolean freeToActivate(final SpellAbility ma, final Card c) {
            final Cost cost = ma.getPayCosts();
            if (cost == null) {
                return true;
            }
            for (final CostPart part : cost.getCostParts()) {
                if (part instanceof CostTap) {
                    if (c.isTapped() || c.isSick()) {
                        return false;
                    }
                } else if (part instanceof CostSacrifice) {
                    if (!part.payCostFromSource()) {
                        return false;
                    }
                } else if (!(part instanceof CostPayLife)) {
                    return false; // filters, counters, discards and the like are not free mana
                }
            }
            return true;
        }

        /** Colour masks (ManaAtom bits) of the mana one activation makes; empty when it cannot be told safely. */
        private static int[] produced(final SpellAbility ma, final AbilityManaPart part) {
            final String text = part.getOrigProduced();
            if (text == null || text.isEmpty() || text.contains("Special")) {
                return new int[0];
            }
            int amount = 1;
            try {
                amount = Math.max(1, Integer.parseInt(ma.getParamOrDefault("Amount", "1").trim()));
            } catch (final NumberFormatException e) {
                amount = 1; // a computed amount: count the one mana it surely makes
            }
            final List<Integer> masks = new ArrayList<>();
            if (text.startsWith("Combo") || text.contains("Any") || text.contains("Chosen")) {
                int mask = text.contains("Any") || text.contains("Chosen") || text.contains("ColorIdentity") ? ANY_COLOR : 0;
                for (final String token : text.split("\\s+")) {
                    mask |= colourOf(token);
                }
                if (mask != 0) {
                    masks.add(mask);
                }
            } else {
                for (final String token : text.trim().split("\\s+")) {
                    final int mask = colourOf(token);
                    if (mask != 0) {
                        masks.add(mask);
                    }
                }
            }
            final int[] out = new int[masks.size() * amount];
            for (int i = 0; i < out.length; i++) {
                out[i] = masks.get(i % masks.size());
            }
            return out;
        }

        private static int colourOf(final String token) {
            switch (token) {
                case "W": return ManaAtom.WHITE;
                case "U": return ManaAtom.BLUE;
                case "B": return ManaAtom.BLACK;
                case "R": return ManaAtom.RED;
                case "G": return ManaAtom.GREEN;
                case "C": return COLORLESS;
                default: return 0;
            }
        }

        /**
         * Whether the units can pay the cost with X = 1 (casting for X = 0 is rarely a real option):
         * coloured symbols are matched to distinct sources (bipartite matching), the rest must cover
         * the generic part. Phyrexian symbols are paid with life while the player has more than 2;
         * {2/W} falls back to two generic. Cost reductions are ignored, so a reduced spell can be
         * missed but never wrongly counted.
         */
        static boolean canPayMana(final List<Unit> units, final ManaCost cost, final Player p, final SpellAbility sa) {
            int generic = cost.getGenericCost();
            final List<Integer> need = new ArrayList<>();
            final List<Integer> orTwo = new ArrayList<>();
            int life = p.getLife();
            for (final ManaCostShard shard : cost) {
                final int bits = shard.getShard();
                final int colours = bits & (ANY_COLOR | COLORLESS);
                if ((bits & ManaAtom.IS_X) != 0) {
                    generic++;
                    continue;
                }
                if ((bits & ManaAtom.OR_2_LIFE) != 0 && life > 2) {
                    life -= 2;
                    continue;
                }
                if (colours == 0 || (bits & ManaAtom.IS_SNOW) != 0) {
                    generic++;
                } else if ((bits & ManaAtom.OR_2_GENERIC) != 0) {
                    orTwo.add(colours);
                } else {
                    need.add(colours);
                }
            }
            final int n = units.size();
            final int[] mask = new int[n];
            final int[] owner = new int[n];
            for (int i = 0; i < n; i++) {
                mask[i] = units.get(i).maskFor(sa);
                owner[i] = -1;
            }
            final List<Integer> all = new ArrayList<>(need);
            all.addAll(orTwo);
            int matched = 0;
            for (int k = 0; k < all.size(); k++) {
                if (augment(k, all, mask, owner, new boolean[n])) {
                    matched++;
                } else if (k >= need.size()) {
                    generic += 2;
                } else {
                    return false;
                }
            }
            return n - matched >= generic;
        }

        private static boolean augment(final int k, final List<Integer> need, final int[] mask, final int[] owner, final boolean[] seen) {
            for (int u = 0; u < mask.length; u++) {
                if (seen[u] || (mask[u] & need.get(k)) == 0) {
                    continue;
                }
                seen[u] = true;
                if (owner[u] < 0 || augment(owner[u], need, mask, owner, seen)) {
                    owner[u] = k;
                    return true;
                }
            }
            return false;
        }

        // ----------------------------------------------------------- helpers

        /** The spells a card in hand offers: its face, plus the other half or face it can be cast as. */
        private static List<SpellAbility> spellsOf(final Card c) {
            final List<SpellAbility> out = new ArrayList<>();
            addSpells(out, c.getSpells());
            if (c.getCurrentStateName() == CardStateName.Original) {
                if (c.isModal() && c.hasState(CardStateName.Backside)) {
                    addSpells(out, c.getState(CardStateName.Backside).getSpellAbilities());
                }
                if (c.hasState(CardStateName.Secondary)) {
                    addSpells(out, c.getState(CardStateName.Secondary).getSpellAbilities());
                }
                if (c.isSplitCard()) {
                    for (final CardStateName half : new CardStateName[] {CardStateName.LeftSplit, CardStateName.RightSplit}) {
                        if (c.hasState(half)) {
                            addSpells(out, c.getState(half).getSpellAbilities());
                        }
                    }
                }
            }
            return out;
        }

        private static void addSpells(final List<SpellAbility> out, final Iterable<SpellAbility> from) {
            for (final SpellAbility sa : from) {
                if (sa != null && sa.isSpell() && !sa.isLandAbility()) {
                    out.add(sa);
                }
            }
        }

        private static List<SpellAbility> chainOf(final SpellAbility first) {
            final List<SpellAbility> out = new ArrayList<>();
            for (SpellAbility s = first; s != null && out.size() < 32; s = s.getSubAbility()) {
                out.add(s);
            }
            return out;
        }

        private SpellAbility findOnStack(final int id) {
            for (final SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility sa = si.getSpellAbility();
                if (sa != null && sa.getId() == id) {
                    return sa;
                }
            }
            return null;
        }

        private int seatOfPlayer(final Player p) {
            final Integer seat = p == null ? null : seatByPlayerId.get(p.getId());
            return seat == null ? -1 : seat;
        }

        private int seatOf(final PlayerView view) {
            if (view == null) {
                return -1;
            }
            final Integer seat = seatByPlayerId.get(view.getId());
            return seat == null ? -1 : seat;
        }

        private void count(final List<Map<String, Integer>> target, final int seat, final CardView view) {
            if (seat < 0 || view == null) {
                return;
            }
            final Card card = game.findById(view.getId());
            final String name = card != null ? nameOf(card) : view.getName();
            if (name != null && !name.isEmpty()) {
                target.get(seat).merge(name, 1, Integer::sum);
            }
        }

        private static String nameOf(final Card card) {
            final IPaperCard paper = card.getPaperCard();
            return paper != null ? paper.getName() : card.getName();
        }

        // ------------------------------------------------- decision snapshots

        // Optional (job field snap=PATH, enableSnapshots): one JSON line per decision point with what the deciding
        // player may know at that moment, and Forge's choice under a separate key ("forge"). Kinds: "counter" (an
        // opposing spell was cast while the player held a castable counter), "main" (the start of the player's first
        // main phase; the choice is what they cast and played that turn and the mana left at cleanup), "attack",
        // "block" (the state just before the declaration; only when the player had a creature that could) and
        // "mulligan" (each hand decided on, keep or mulligan). Like the rest of the tracker it only reads state.

        /** One decision point. The choice stays null until Forge's answer is seen; unresolved ones are closed at the end. */
        private static final class Snap {
            final String kind;
            final int seat;
            final int spellId; // "counter": the spell on the stack; otherwise -1
            PhaseType phase; // "main2", "endstep": the step whose casts are its choice
            final List<String> casts = new ArrayList<>();
            final List<String> lands = new ArrayList<>();
            String body; // the line's fields before "forge", without the braces
            String choice;

            Snap(final String kind, final int seat, final int spellId) {
                this.kind = kind;
                this.seat = seat;
                this.spellId = spellId;
            }
        }

        /** A hand before the first turn: the state when it was complete, how many mulligans came before it. */
        private static final class HandSnap {
            final int seat;
            final String state;
            final int mulligans;
            final String choice;

            HandSnap(final int seat, final String state, final int mulligans, final String choice) {
                this.seat = seat;
                this.state = state;
                this.mulligans = mulligans;
                this.choice = choice;
            }
        }

        private List<Snap> snaps = null; // null: snapshots are off
        private String snapGame = "";
        private List<String> snapDecks = Collections.emptyList();
        private final List<Snap> openCounters = new ArrayList<>();
        private final List<Snap> openCombat = new ArrayList<>();
        private final List<Snap> openSteps = new ArrayList<>(); // "upkeep", "draw", "main2", "endstep" until their step ends
        private int pendingDraw = -1; // the active seat in its draw step until the step's draw reaches its hand
        private Snap mainSnap = null;
        private int mainTurn = -1;
        private final List<String> mainCasts = new ArrayList<>();
        private final List<String> mainLands = new ArrayList<>();
        // Before the first turn: the state each time a card reaches a hand (the last one is the whole hand), frozen
        // when cards start going back to the library (a mulligan, or London's bottoming after a keep).
        private String[] handState;
        private String[] leavingState;
        private String[] mulliganedState; // a hand that went back and was replaced by a new draw: a mulligan
        private List<List<String>> leaving;
        private int[] mulligansSoFar;
        private final List<HandSnap> handSnaps = new ArrayList<>();

        void enableSnapshots(final String gameId, final List<String> deckNames) {
            final int n = deckNames.size();
            snaps = new ArrayList<>();
            snapGame = gameId;
            snapDecks = new ArrayList<>(deckNames);
            handState = new String[n];
            leavingState = new String[n];
            mulliganedState = new String[n];
            leaving = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                leaving.add(new ArrayList<>());
            }
            mulligansSoFar = new int[n];
        }

        /** The snapshot lines, in the order the decisions came up; call after finish(). */
        List<String> snapshotLines() {
            final List<String> out = new ArrayList<>();
            if (snaps == null) {
                return out;
            }
            for (final Snap s : snaps) {
                if (s.body != null) {
                    out.add("{" + s.body + ",\"forge\":" + (s.choice == null ? "{\"unresolved\":true}" : s.choice) + "}");
                }
            }
            return out;
        }

        /** The LLM pilot, told of every snapshot, cast and land play; null without decide=. */
        Pilot pilot = null;

        private Snap addSnap(final String kind, final Player p, final int seat, final int spellId, final String state,
                             final String context) {
            return addSnap(kind, p, seat, spellId, state, context, -1);
        }

        /** count: what the pilot's close filter needs (the attack's candidates, the attackers of a block), else -1. */
        private Snap addSnap(final String kind, final Player p, final int seat, final int spellId, final String state,
                             final String context, final int count) {
            final Snap s = new Snap(kind, seat, spellId);
            final String opponentDeck = seat == 0 && snapDecks.size() > 1 ? snapDecks.get(1)
                    : seat > 0 ? snapDecks.get(0) : null;
            s.body = "\"type\":\"decision\",\"game\":" + quote(snapGame) + ",\"n\":" + snaps.size()
                    + ",\"kind\":" + quote(kind) + ",\"seat\":" + seat
                    + ",\"deck\":" + quote(seat < snapDecks.size() ? snapDecks.get(seat) : null)
                    + ",\"opponentDeck\":" + quote(opponentDeck)
                    + ",\"state\":" + (state != null ? state : stateJson(p)) + ",\"context\":" + context;
            snaps.add(s);
            if (pilot != null) {
                pilot.onSnapshot(kind, p, seat, snaps.size() - 1, "{" + s.body + "}", count, spellId);
            }
            return s;
        }

        private void snapTurnBegan(final GameEventTurnBegan event) {
            for (final Snap s : openCounters) {
                if (s.choice == null) {
                    s.choice = "{\"action\":\"pass\",\"result\":\"left the stack\"}";
                }
            }
            openCounters.clear();
            closeSteps(null);
            castLastTurn = castThisTurn;
            castThisTurn = new ArrayList<>();
            abilitiesLastTurn = abilitiesThisTurn;
            abilitiesThisTurn = new ArrayList<>();
            diedThisTurn = new ArrayList<>();
            if (!started) {
                flushHands(seatOf(event.turnOwner()));
            }
        }

        /** The hands decided on before the first turn, in order, now that it is known who plays first. */
        private void flushHands(final int first) {
            for (int seat = 0; seat < handState.length; seat++) {
                final boolean bottoming = leavingState[seat] != null;
                final String state = bottoming ? leavingState[seat] : handState[seat];
                if (state != null) {
                    handSnaps.add(new HandSnap(seat, state, mulligansSoFar[seat],
                            "{\"action\":\"keep\",\"bottom\":" + namesJson(bottoming ? leaving.get(seat) : new ArrayList<>()) + "}"));
                }
            }
            for (final HandSnap h : handSnaps) {
                final String context = "{\"mulligansSoFar\":" + h.mulligans + ",\"onThePlay\":"
                        + (first < 0 ? "null" : String.valueOf(first == h.seat)) + "}";
                addSnap("mulligan", null, h.seat, -1, h.state, context).choice = h.choice;
            }
            handSnaps.clear();
        }

        private void snapPregameMove(final GameEventCardChangeZone event) {
            if (event.from() == null || event.to() == null) {
                return;
            }
            final ZoneType from = event.from().zoneType();
            final ZoneType to = event.to().zoneType();
            if (from == ZoneType.Library && to == ZoneType.Hand) {
                final int seat = seatOf(event.to().player());
                final Player p = playerOfSeat(seat);
                if (p != null) {
                    if (leavingState[seat] != null) {
                        mulliganedState[seat] = leavingState[seat];
                    }
                    leavingState[seat] = null;
                    leaving.get(seat).clear();
                    handState[seat] = stateJson(p);
                }
            } else if (from == ZoneType.Hand && to == ZoneType.Library) {
                final int seat = seatOf(event.from().player());
                if (seat < 0) {
                    return;
                }
                if (leavingState[seat] == null) {
                    leavingState[seat] = handState[seat];
                }
                final Card c = event.card() == null ? null : game.findById(event.card().getId());
                leaving.get(seat).add(c != null ? nameOf(c) : event.card() == null ? "?" : event.card().getName());
            }
        }

        private void onMulligan(final GameEventMulligan event) {
            final int seat = seatOf(event.player());
            if (seat < 0 || started) {
                return;
            }
            // The new hand is already drawn; the decision was on the one frozen when it went back.
            if (mulliganedState[seat] != null) {
                handSnaps.add(new HandSnap(seat, mulliganedState[seat], mulligansSoFar[seat], "{\"action\":\"mulligan\"}"));
            }
            mulliganedState[seat] = null;
            mulligansSoFar[seat]++;
        }

        private void snapCounterWindow(final Player p, final int seat, final SpellAbility spell, final Set<String> counters) {
            final Card host = spell.getHostCard();
            final String spellName = host.isFaceDown() ? "face-down spell" : nameOf(host);
            final String context = "{\"spell\":{\"id\":" + host.getId() + ",\"name\":" + quote(spellName)
                    + ",\"manaValue\":" + host.getCMC() + ",\"caster\":\"opponent\"},\"castableCounters\":"
                    + namesJson(new ArrayList<>(counters)) + "}";
            openCounters.add(addSnap("counter", p, seat, spell.getId(), null, context));
        }

        private void snapCast(final int seat, final String name, final SpellAbility sa) {
            noteTurnCast(seat, sa);
            if (mainSnap != null && mainSnap.choice == null && seat == mainSnap.seat
                    && game.getPhaseHandler().getTurn() == mainTurn) {
                final PhaseType ph = game.getPhaseHandler().getPhase();
                mainCasts.add("{\"name\":" + quote(name) + ",\"phase\":" + quote(ph == null ? null : ph.name())
                        + ",\"targets\":" + namesJson(chainTargets(sa, sa.getActivatingPlayer())) + "}");
            }
            for (final Snap st : openSteps) {
                if (st.seat == seat) {
                    st.casts.add("{\"name\":" + quote(name) + ",\"targets\":"
                            + namesJson(chainTargets(sa, sa.getActivatingPlayer())) + "}");
                }
            }
            if (openCounters.isEmpty()) {
                return;
            }
            for (final SpellAbility s : chainOf(sa)) {
                if (s.getApi() != ApiType.Counter || s.getTargets() == null) {
                    continue;
                }
                for (final SpellAbility t : s.getTargets().getTargetSpells()) {
                    for (int i = openCounters.size() - 1; i >= 0; i--) {
                        final Snap w = openCounters.get(i);
                        if (w.seat == seat && w.spellId == t.getId()) {
                            w.choice = "{\"action\":\"counter\",\"with\":" + quote(name) + "}";
                            openCounters.remove(i);
                        }
                    }
                }
            }
        }

        private void snapLand(final int seat, final CardView land) {
            for (final Snap st : openSteps) {
                if (st.seat == seat && land != null) {
                    final Card c = game.findById(land.getId());
                    st.lands.add(c != null ? nameOf(c) : land.getName());
                }
            }
            if (mainSnap != null && mainSnap.choice == null && seat == mainSnap.seat && land != null
                    && game.getPhaseHandler().getTurn() == mainTurn) {
                final Card c = game.findById(land.getId());
                mainLands.add(c != null ? nameOf(c) : land.getName());
            }
        }

        private void snapResolved(final int spellId, final boolean fizzled) {
            for (int i = openCounters.size() - 1; i >= 0; i--) {
                final Snap w = openCounters.get(i);
                if (w.spellId == spellId) {
                    w.choice = "{\"action\":\"pass\",\"result\":" + quote(fizzled ? "fizzled" : "resolved") + "}";
                    openCounters.remove(i);
                }
            }
        }

        private void closeMain() {
            if (mainSnap == null || mainSnap.choice != null) {
                return;
            }
            final Player p = playerOfSeat(mainSnap.seat);
            mainSnap.choice = "{\"cast\":[" + String.join(",", mainCasts) + "],\"lands\":" + namesJson(mainLands)
                    + ",\"manaOpenAtCleanup\":" + (p == null ? "null" : String.valueOf(manaUnits(p).size())) + "}";
        }

        private void snapPhase(final GameEventTurnPhase event) {
            // A declaration that produced no event (nobody attacked or blocked) has passed by the next step.
            for (final Snap s : openCombat) {
                if (s.choice == null) {
                    s.choice = "attack".equals(s.kind) ? "{\"attackers\":[]}" : "{\"blocks\":[]}";
                }
            }
            openCombat.clear();
            pendingDraw = -1;
            closeSteps(event.phase());
            if (!started) {
                return;
            }
            final PhaseType ph = event.phase();
            final Player active = game.getPhaseHandler().getPlayerTurn();
            final int seat = seatOfPlayer(active);
            final int turn = game.getPhaseHandler().getTurn();
            if (seat < 0 || ph == null) {
                return;
            }
            if (ph == PhaseType.MAIN1 && turn != mainTurn) {
                closeMain();
                mainTurn = turn;
                mainCasts.clear();
                mainLands.clear();
                mainSnap = addSnap("main", active, seat, -1, null, "{}");
            } else if (ph == PhaseType.CLEANUP && turn == mainTurn) {
                closeMain();
            } else if (ph == PhaseType.UPKEEP) {
                // The player's own upkeep: an instant or flash card could be used before the draw.
                final List<String> castable = castableNames(active, seat, true);
                if (!castable.isEmpty()) {
                    openStep("upkeep", active, seat, ph, castable);
                }
            } else if (ph == PhaseType.DRAW) {
                // The step's event comes before the draw; the snapshot waits for the drawn card (snapDrawn).
                pendingDraw = seat;
            } else if (ph == PhaseType.MAIN2) {
                // After combat: only when something in hand could be cast now (sorcery timing).
                final List<String> castable = castableNames(active, seat, false);
                if (!castable.isEmpty()) {
                    openStep("main2", active, seat, ph, castable);
                }
            } else if (ph == PhaseType.END_OF_TURN) {
                // The opponent's end step: the last chance to use an instant or flash card before the turn passes.
                for (final Player p : game.getRegisteredPlayers()) {
                    final int ps = seatOfPlayer(p);
                    if (ps < 0 || p == active || !p.isInGame()) {
                        continue;
                    }
                    final List<String> castable = castableNames(p, ps, true);
                    if (!castable.isEmpty()) {
                        openStep("endstep", p, ps, ph, castable);
                    }
                }
            } else if (ph == PhaseType.COMBAT_DECLARE_ATTACKERS) {
                final List<String> ids = new ArrayList<>();
                for (final Card c : active.getCardsIn(ZoneType.Battlefield)) {
                    if (c.isCreature() && !c.isPhasedOut() && !c.isTapped() && !c.isSick() && !c.hasKeyword(Keyword.DEFENDER)) {
                        ids.add(String.valueOf(c.getId()));
                    }
                }
                if (!ids.isEmpty()) {
                    openCombat.add(addSnap("attack", active, seat, -1, null, "{\"canAttack\":[" + String.join(",", ids) + "]}",
                            ids.size()));
                }
            } else if (ph == PhaseType.COMBAT_DECLARE_BLOCKERS) {
                final Combat combat = game.getPhaseHandler().getCombat();
                if (combat == null) {
                    return;
                }
                for (final Player p : game.getRegisteredPlayers()) {
                    final int ps = seatOfPlayer(p);
                    if (ps < 0 || p == active || !p.isInGame() || !hasUntappedCreature(p)) {
                        continue;
                    }
                    final List<String> attackers = new ArrayList<>();
                    for (final Card a : combat.getAttackers()) {
                        final GameEntity d = combat.getDefenderByAttacker(a);
                        final String at = d == p ? "you" : d instanceof Card && ((Card) d).getController() == p
                                ? nameOf((Card) d) : null;
                        if (at != null) {
                            attackers.add("{\"id\":" + a.getId() + ",\"name\":" + quote(nameOf(a)) + ",\"attacking\":" + quote(at) + "}");
                        }
                    }
                    if (!attackers.isEmpty()) {
                        openCombat.add(addSnap("block", p, ps, -1, null, "{\"attackers\":[" + String.join(",", attackers) + "]}",
                                attackers.size()));
                    }
                }
            }
        }

        /** The draw step's first draw has reached the active player's hand: now they decide with that card. */
        private void snapDrawn(final GameEventCardChangeZone event) {
            if (event.from() == null || event.to() == null || event.from().zoneType() != ZoneType.Library
                    || event.to().zoneType() != ZoneType.Hand || seatOf(event.to().player()) != pendingDraw
                    || game.getPhaseHandler().getPhase() != PhaseType.DRAW) {
                return;
            }
            final int seat = pendingDraw;
            pendingDraw = -1;
            final Player p = playerOfSeat(seat);
            if (p == null) {
                return;
            }
            final List<String> castable = castableNames(p, seat, true);
            if (!castable.isEmpty()) {
                openStep("draw", p, seat, PhaseType.DRAW, castable);
            }
        }

        /** Non-land cards in hand castable now (the tracker's own check); instant speed only if asked. Sorted, distinct. */
        private List<String> castableNames(final Player p, final int seat, final boolean instantSpeed) {
            final List<Unit> units = manaUnits(p);
            final Set<String> out = new TreeSet<>();
            for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                try {
                    if (!c.isLand() && !out.contains(nameOf(c)) && castableNow(p, c, units, instantSpeed)) {
                        out.add(nameOf(c));
                    }
                } catch (final Throwable t) {
                    ignored(t);
                }
            }
            return new ArrayList<>(out);
        }

        private void openStep(final String kind, final Player p, final int seat, final PhaseType ph, final List<String> castable) {
            final Snap s = addSnap(kind, p, seat, -1, null, "{\"castable\":" + namesJson(castable) + "}");
            s.phase = ph;
            openSteps.add(s);
        }

        /** Ends the open "main2" / "endstep" decisions whose step is over (all of them when phase is null). */
        private void closeSteps(final PhaseType phase) {
            for (int i = openSteps.size() - 1; i >= 0; i--) {
                final Snap s = openSteps.get(i);
                if (phase != null && phase == s.phase) {
                    continue; // a repeated step
                }
                s.choice = "{\"cast\":[" + String.join(",", s.casts) + "],\"lands\":" + namesJson(s.lands) + "}";
                openSteps.remove(i);
            }
        }

        private static boolean hasUntappedCreature(final Player p) {
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (c.isCreature() && !c.isPhasedOut() && !c.isTapped()) {
                    return true;
                }
            }
            return false;
        }

        private Snap openCombatSnap(final String kind, final int seat) {
            for (final Snap s : openCombat) {
                if (s.kind.equals(kind) && s.seat == seat && s.choice == null) {
                    return s;
                }
            }
            return null;
        }

        private void onAttackersDeclared(final GameEventAttackersDeclared event) {
            final Snap s = openCombatSnap("attack", seatOf(event.player()));
            if (s == null || event.attackersMap() == null) {
                return;
            }
            final Map<Integer, String> out = new TreeMap<>();
            for (final Map.Entry<GameEntityView, CardView> e : event.attackersMap().entries()) {
                final GameEntityView d = e.getKey();
                String target = "opponent";
                if (d instanceof CardView) {
                    final Card c = game.findById(d.getId());
                    target = c != null ? nameOf(c) : ((CardView) d).getName();
                }
                final Card a = game.findById(e.getValue().getId());
                out.put(e.getValue().getId(), "{\"id\":" + e.getValue().getId() + ",\"name\":"
                        + quote(a != null ? nameOf(a) : e.getValue().getName()) + ",\"attacking\":" + quote(target) + "}");
            }
            s.choice = "{\"attackers\":[" + String.join(",", out.values()) + "]}";
        }

        private void onBlockersDeclared(final GameEventBlockersDeclared event) {
            final Snap s = openCombatSnap("block", seatOf(event.defendingPlayer()));
            if (s == null || event.blockers() == null) {
                return;
            }
            final Map<String, String> out = new TreeMap<>();
            for (final Multimap<CardView, CardView> byAttacker : event.blockers().values()) {
                for (final Map.Entry<CardView, CardView> e : byAttacker.entries()) {
                    final int attacker = e.getKey().getId();
                    final int blocker = e.getValue().getId();
                    if (attacker == blocker) {
                        continue; // Forge lists an unblocked attacker as blocking itself
                    }
                    final Card b = game.findById(blocker);
                    out.put(String.format("%09d-%09d", blocker, attacker), "{\"blocker\":" + blocker + ",\"name\":"
                            + quote(b != null ? nameOf(b) : e.getValue().getName()) + ",\"attacker\":" + attacker + "}");
                }
            }
            s.choice = "{\"blocks\":[" + String.join(",", out.values()) + "]}";
        }

        /** At the end of the game (driver thread): hands never followed by a first turn, and the open main phase. */
        private void snapFinish() {
            if (!started) {
                flushHands(-1);
            }
            closeMain();
            closeSteps(null);
            for (final Snap s : snaps) {
                if (s.choice == null) {
                    s.choice = "{\"unresolved\":\"game ended\"}";
                }
            }
        }

        private Player playerOfSeat(final int seat) {
            if (seat < 0) {
                return null;
            }
            for (final Player p : game.getRegisteredPlayers()) {
                if (seatOfPlayer(p) == seat) {
                    return p;
                }
            }
            return null;
        }

        /** The targets of one ability (not its sub-abilities), as player me sees them. */
        private static void addTargets(final List<String> out, final SpellAbility sa, final Player me) {
            if (sa.getTargets() == null) {
                return;
            }
            for (final Card t : sa.getTargets().getTargetCards()) {
                out.add(t.isFaceDown() && t.getController() != me ? "face-down card" : nameOf(t) + " (" + t.getId() + ")");
            }
            for (final SpellAbility t : sa.getTargets().getTargetSpells()) {
                out.add(t.getHostCard() == null ? "a spell" : "spell " + nameOf(t.getHostCard()));
            }
            for (final Player t : sa.getTargets().getTargetPlayers()) {
                out.add(t == me ? "you" : "opponent");
            }
        }

        /** Every target chosen for a spell, its sub-abilities and modes included, as its caster sees them. */
        private static List<String> chainTargets(final SpellAbility sa, final Player me) {
            final List<String> out = new ArrayList<>();
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                addTargets(out, s, me);
            }
            return out;
        }

        /** Spells cast this turn and the turn before (seat, name; face-down spells unnamed for the other seat). */
        private List<Object[]> castThisTurn = new ArrayList<>();
        private List<Object[]> castLastTurn = new ArrayList<>();

        /** Activated abilities and triggers put on the stack this turn and the turn before: seat, source, face down, kind, text. */
        private List<Object[]> abilitiesThisTurn = new ArrayList<>();
        private List<Object[]> abilitiesLastTurn = new ArrayList<>();
        /** Creatures put into a graveyard from the battlefield this turn: seat of their controller, name, token. */
        private List<Object[]> diedThisTurn = new ArrayList<>();
        /** Per seat, ids of cards in another player's hand that this seat has seen (revealed, or returned from a public zone). */
        private final Map<Integer, Set<Integer>> knownCards = new HashMap<>();
        /** Most abilities listed per player and turn; the rest are counted. */
        private static final int MAX_ABILITIES = 25;
        private static final int MAX_TEXT = 200;

        private void noteTurnAbility(final StackItemView item) {
            final CardView src = item.getSourceCard();
            String text = item.getText();
            if (text != null && text.length() > MAX_TEXT) {
                text = text.substring(0, MAX_TEXT - 3) + "...";
            }
            abilitiesThisTurn.add(new Object[] {seatOf(item.getActivatingPlayer()), src == null ? null : src.getName(),
                    src != null && src.isFaceDown(), item.isTrigger() ? "trigger" : "ability", text});
        }

        private static boolean publicZone(final ZoneType z) {
            return z == ZoneType.Battlefield || z == ZoneType.Graveyard || z == ZoneType.Exile || z == ZoneType.Stack
                    || z == ZoneType.Command;
        }

        /** Cards leaving a hand are no longer known; cards entering one from a public zone are known to everyone. */
        private void noteMove(final GameEventCardChangeZone event) {
            if (event.card() == null || event.from() == null || event.to() == null) {
                return;
            }
            final int id = event.card().getId();
            final ZoneType from = event.from().zoneType();
            final ZoneType to = event.to().zoneType();
            if (from == ZoneType.Hand) {
                for (final Set<Integer> known : knownCards.values()) {
                    known.remove(id);
                }
            }
            if (to == ZoneType.Hand && publicZone(from) && !event.card().isFaceDown()) {
                final int owner = seatOf(event.to().player());
                for (final Player p : game.getRegisteredPlayers()) {
                    final int seat = seatOfPlayer(p);
                    if (seat >= 0 && seat != owner) {
                        knownCards.computeIfAbsent(seat, k -> new HashSet<>()).add(id);
                    }
                }
            }
            if (from == ZoneType.Battlefield && to == ZoneType.Graveyard && event.card().getCurrentState() != null
                    && event.card().getCurrentState().isCreature()) {
                diedThisTurn.add(new Object[] {seatOf(event.from().player()), event.card().getName(), event.card().isToken()});
            }
        }

        /**
         * A resolved effect that reveals a player's hand to its controller (a Discard whose Mode$ reveals the hand,
         * as Duress does, or RevealHand): the cards then in the targeted players' hands become known to the controller.
         */
        private void noteReveal(final SpellAbility resolved) {
            final Player activator = resolved == null ? null : resolved.getActivatingPlayer();
            if (activator == null) {
                return;
            }
            boolean reveals = false;
            final Set<Player> players = new HashSet<>();
            for (SpellAbility s = resolved; s != null; s = s.getSubAbility()) {
                final ApiType api = s.getApi();
                if (api == ApiType.RevealHand || (api == ApiType.Discard && s.getParamOrDefault("Mode", "").startsWith("Reveal"))) {
                    reveals = true;
                }
                if (s.usesTargeting()) {
                    for (final Player t : s.getTargets().getTargetPlayers()) {
                        players.add(t);
                    }
                }
            }
            if (!reveals) {
                return;
            }
            final int seat = seatOfPlayer(activator);
            for (final Player t : players) {
                if (t == activator) {
                    continue;
                }
                for (final Card c : t.getCardsIn(ZoneType.Hand)) {
                    knownCards.computeIfAbsent(seat, k -> new HashSet<>()).add(c.getId());
                }
            }
        }

        private String abilitiesJson(final List<Object[]> list, final int seat, final int viewerSeat) {
            final List<String> out = new ArrayList<>();
            int more = 0;
            for (final Object[] a : list) {
                if ((Integer) a[0] != seat) {
                    continue;
                }
                if (out.size() >= MAX_ABILITIES) {
                    more++;
                    continue;
                }
                final boolean hidden = (Boolean) a[2] && seat != viewerSeat;
                out.add("{\"source\":" + quote(hidden ? "face-down permanent" : (String) a[1]) + ",\"kind\":" + quote((String) a[3])
                        + ",\"text\":" + quote(hidden ? null : abilityText((String) a[4], viewerSeat)) + "}");
            }
            return "{\"items\":[" + String.join(",", out) + "],\"more\":" + more + "}";
        }

        /** Stack text as the viewer reads it: players as you / opponent, Forge's bracketed annotations dropped. */
        private String abilityText(final String text, final int viewerSeat) {
            if (text == null) {
                return null;
            }
            String t = text.replaceAll("\\s*\\[[A-Z][A-Za-z ]*: [^\\]]*\\]", "");
            for (final Player p : game.getRegisteredPlayers()) {
                if (p.getName() != null && !p.getName().isEmpty()) {
                    t = t.replace(p.getName(), seatOfPlayer(p) == viewerSeat ? "you" : "opponent");
                }
            }
            return t.trim();
        }

        /** Turn conditions of one player this turn, all public: Forge's own counters plus the creatures that died. */
        private String thisTurnJson(final Player p) {
            final int seat = seatOfPlayer(p);
            final List<String> died = new ArrayList<>();
            for (final Object[] d : diedThisTurn) {
                if ((Integer) d[0] == seat) {
                    died.add((Boolean) d[2] ? d[1] + " (token)" : (String) d[1]);
                }
            }
            final List<String> sacrificed = new ArrayList<>();
            for (final Card c : p.getSacrificedThisTurn()) {
                sacrificed.add(nameOf(c));
            }
            final List<String> discarded = new ArrayList<>();
            for (final Card c : p.getDiscardedThisTurn()) {
                discarded.add(nameOf(c));
            }
            return "{\"crimes\":" + p.getCommittedCrimeThisTurn() + ",\"lifeGained\":" + p.getLifeGainedThisTurn()
                    + ",\"lifeLost\":" + p.getLifeLostThisTurn() + ",\"cardsDrawn\":" + p.getNumDrawnThisTurn()
                    + ",\"tokensCreated\":" + p.getNumTokenCreatedThisTurn() + ",\"creaturesDied\":" + namesJson(died)
                    + ",\"sacrificed\":" + namesJson(sacrificed) + ",\"discarded\":" + namesJson(discarded) + "}";
        }

        private void noteTurnCast(final int seat, final SpellAbility sa) {
            castThisTurn.add(new Object[] {seat, nameOf(sa.getHostCard()), sa.getHostCard().isFaceDown()});
        }

        private String castsJson(final List<Object[]> casts, final int seat, final int viewerSeat) {
            final List<String> names = new ArrayList<>();
            for (final Object[] c : casts) {
                if ((Integer) c[0] == seat) {
                    names.add((Boolean) c[2] && seat != viewerSeat ? "face-down spell" : (String) c[1]);
                }
            }
            return namesJson(names);
        }

        /** What player p may know: own hand, both battlefields, graveyards, face-up exile, the stack, counts. */
        private String stateJson(final Player me) {
            Player opp = null;
            for (final Player p : game.getRegisteredPlayers()) {
                if (p != me && seatOfPlayer(p) >= 0) {
                    opp = p;
                    break;
                }
            }
            final PhaseType ph = game.getPhaseHandler().getPhase();
            final Player active = game.getPhaseHandler().getPlayerTurn();
            final StringBuilder sb = new StringBuilder(1024);
            sb.append("{\"turn\":").append(game.getPhaseHandler().getTurn());
            sb.append(",\"phase\":").append(quote(ph == null ? null : ph.name()));
            sb.append(",\"activePlayer\":").append(active == null ? "null" : quote(active == me ? "you" : "opponent"));
            sb.append(",\"you\":").append(playerJson(me, me, true));
            sb.append(",\"opponent\":").append(opp == null ? "null" : playerJson(opp, me, false));
            final int meSeat = seatOfPlayer(me);
            final int oppSeat = opp == null ? -2 : seatOfPlayer(opp);
            sb.append(",\"spellsThisTurn\":{\"you\":").append(castsJson(castThisTurn, meSeat, meSeat))
                    .append(",\"opponent\":").append(castsJson(castThisTurn, oppSeat, meSeat)).append('}');
            sb.append(",\"spellsLastTurn\":{\"you\":").append(castsJson(castLastTurn, meSeat, meSeat))
                    .append(",\"opponent\":").append(castsJson(castLastTurn, oppSeat, meSeat)).append('}');
            sb.append(",\"abilitiesThisTurn\":{\"you\":").append(abilitiesJson(abilitiesThisTurn, meSeat, meSeat))
                    .append(",\"opponent\":").append(abilitiesJson(abilitiesThisTurn, oppSeat, meSeat)).append('}');
            sb.append(",\"abilitiesLastTurn\":{\"you\":").append(abilitiesJson(abilitiesLastTurn, meSeat, meSeat))
                    .append(",\"opponent\":").append(abilitiesJson(abilitiesLastTurn, oppSeat, meSeat)).append('}');
            sb.append(",\"stack\":[");
            boolean first = true;
            for (final SpellAbilityStackInstance si : game.getStack()) {
                final SpellAbility sa = si.getSpellAbility();
                final Card src = si.getSourceCard();
                final boolean mine = si.getActivatingPlayer() == me;
                sb.append(first ? "" : ",").append("{\"name\":")
                        .append(quote(src == null ? null : src.isFaceDown() && !mine ? "face-down spell" : nameOf(src)));
                sb.append(",\"controller\":").append(quote(mine ? "you" : "opponent"));
                sb.append(",\"kind\":").append(quote(sa == null ? null : sa.isSpell() ? "spell" : sa.isTrigger() ? "trigger" : "ability"));
                final List<String> targets = new ArrayList<>();
                if (sa != null) {
                    addTargets(targets, sa, me);
                }
                sb.append(",\"targets\":").append(namesJson(targets)).append('}');
                first = false;
            }
            return sb.append("]}").toString();
        }

        private String playerJson(final Player p, final Player viewer, final boolean own) {
            final StringBuilder sb = new StringBuilder(512);
            sb.append("{\"life\":").append(p.getLife());
            if (p.getPoisonCounters() > 0) {
                sb.append(",\"poison\":").append(p.getPoisonCounters());
            }
            if (own) {
                final List<String> hand = new ArrayList<>();
                for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                    hand.add(nameOf(c));
                }
                Collections.sort(hand);
                sb.append(",\"hand\":").append(namesJson(hand));
            }
            sb.append(",\"handCount\":").append(p.getCardsIn(ZoneType.Hand).size());
            sb.append(",\"library\":").append(p.getCardsIn(ZoneType.Library).size());
            sb.append(",\"landsPlayedThisTurn\":").append(p.getLandsPlayedThisTurn());
            sb.append(",\"thisTurn\":").append(thisTurnJson(p));
            if (!own) {
                final Set<Integer> known = knownCards.getOrDefault(seatOfPlayer(viewer), Collections.emptySet());
                final List<String> names = new ArrayList<>();
                for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                    if (known.contains(c.getId())) {
                        names.add(nameOf(c));
                    }
                }
                Collections.sort(names);
                sb.append(",\"knownInHand\":").append(namesJson(names));
            }
            final List<Unit> units = manaUnits(p);
            sb.append(",\"manaOpen\":").append(units.size());
            // Mana with a spending rule: units usable only under it, and units whose extra colours need it.
            int free = 0;
            final List<String> limits = new ArrayList<>();
            for (final Unit u : units) {
                if (u.freeMask != 0) {
                    free++;
                }
                if (!u.rules.isEmpty()) {
                    limits.add("{\"source\":" + quote(u.source) + ",\"onlyUnderRule\":" + (u.freeMask == 0)
                            + ",\"rule\":" + quote(String.join(" / ", u.rules)) + "}");
                }
            }
            sb.append(",\"manaOpenFree\":").append(free);
            sb.append(",\"manaRestricted\":[").append(String.join(",", limits)).append(']');
            sb.append(",\"battlefield\":[");
            boolean first = true;
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (c.isPhasedOut()) {
                    continue;
                }
                sb.append(first ? "" : ",").append(permanentJson(c, viewer));
                first = false;
            }
            final List<String> graveyard = new ArrayList<>();
            for (final Card c : p.getCardsIn(ZoneType.Graveyard)) {
                graveyard.add(nameOf(c));
            }
            final List<String> exile = new ArrayList<>();
            for (final Card c : p.getCardsIn(ZoneType.Exile)) {
                if (!c.isFaceDown()) {
                    exile.add(nameOf(c));
                }
            }
            sb.append("],\"graveyard\":").append(namesJson(graveyard));
            sb.append(",\"exile\":").append(namesJson(exile));
            return sb.append('}').toString();
        }

        private static String permanentJson(final Card c, final Player viewer) {
            final boolean hidden = c.isFaceDown() && c.getController() != viewer;
            final StringBuilder sb = new StringBuilder(128);
            sb.append("{\"id\":").append(c.getId());
            sb.append(",\"name\":").append(quote(hidden ? "face-down permanent" : nameOf(c)));
            sb.append(",\"types\":").append(quote(String.valueOf(c.getType())));
            sb.append(",\"tapped\":").append(c.isTapped());
            if (c.isCreature()) {
                sb.append(",\"power\":").append(c.getNetPower()).append(",\"toughness\":").append(c.getNetToughness());
                if (c.getDamage() > 0) {
                    sb.append(",\"damage\":").append(c.getDamage());
                }
                if (c.isSick()) {
                    sb.append(",\"sick\":true");
                }
            }
            final Multiset<CounterType> counters = c.getCounters();
            if (counters != null && !counters.isEmpty()) {
                final Map<String, Integer> named = new TreeMap<>();
                for (final Multiset.Entry<CounterType> e : counters.entrySet()) {
                    named.merge(String.valueOf(e.getElement()), e.getCount(), Integer::sum);
                }
                sb.append(",\"counters\":").append(countsJson(named));
            }
            if (c.getAttachedTo() != null) {
                sb.append(",\"attachedTo\":").append(c.getAttachedTo().getId());
            }
            if (c.isToken()) {
                sb.append(",\"token\":true");
                if (!hidden) {
                    sb.append(",\"text\":").append(quote(tokenText(c)));
                }
            }
            if (!hidden) {
                final String chosen = chosenJson(c, viewer);
                if (chosen != null) {
                    sb.append(",\"chosen\":").append(chosen);
                }
            }
            return sb.append('}').toString();
        }

        /**
         * A token's rules text: its script's Oracle text, or else the ability text Forge keeps for display (the card
         * view's cached copy, so nothing is recomputed); "" for a token with no abilities.
         */
        private static String tokenText(final Card c) {
            final String oracle = c.getOracleText();
            if (oracle != null && !oracle.trim().isEmpty()) {
                return oracle.trim();
            }
            final CardView.CardStateView state = c.getView().getCurrentState();
            final String shown = state == null ? null : state.getAbilityText();
            if (shown == null) {
                return "";
            }
            return shown.replaceAll("<[^>]*>", "").replace("\r\n", "\n").replaceAll("\n{2,}", "\n").trim();
        }

        /**
         * The choices made for a permanent (a type, colours, a player, a number, cards, names, a mode, a direction,
         * odd or even, a sector), or null when there are none. The controller sees its own choices, secret ones
         * included; for the other player's permanents only the public view is read (a secret choice is unset there
         * until revealed), and chosen cards only when they are in a public zone.
         */
        private static String chosenJson(final Card c, final Player viewer) {
            final Map<String, String> out = new TreeMap<>();
            final boolean own = c.getController() == viewer;
            final CardView v = c.getView();
            final String type = own ? c.getChosenType() : v.getChosenType();
            if (type != null && !type.isEmpty()) {
                out.put("type", quote(type));
            }
            final String type2 = own ? c.getChosenType2() : v.getChosenType2();
            if (type2 != null && !type2.isEmpty()) {
                out.put("type2", quote(type2));
            }
            final List<String> colours = new ArrayList<>();
            final Iterable<String> cs = own ? c.getChosenColors() : v.getChosenColors();
            if (cs != null) {
                for (final String s : cs) {
                    colours.add(s);
                }
            }
            if (!colours.isEmpty()) {
                out.put("colors", namesJson(colours));
            }
            if (own) {
                if (c.getChosenPlayer() != null) {
                    out.put("player", quote(c.getChosenPlayer() == viewer ? "you" : "opponent"));
                }
            } else if (v.getChosenPlayer() != null) {
                out.put("player", quote(v.getChosenPlayer() == viewer.getView() ? "you" : "opponent"));
            }
            final String number = own ? (c.getChosenNumber() == null ? null : String.valueOf(c.getChosenNumber()))
                    : v.getChosenNumber();
            if (number != null && !number.isEmpty()) {
                out.put("number", quote(number));
            }
            final List<String> cards = new ArrayList<>();
            for (final Card t : c.getChosenCards()) {
                final ZoneType z = t.getZone() == null ? null : t.getZone().getZoneType();
                final boolean visible = !t.isFaceDown() && (z == ZoneType.Battlefield || z == ZoneType.Graveyard
                        || z == ZoneType.Exile || z == ZoneType.Stack || (z == ZoneType.Hand && t.getOwner() == viewer));
                if (own || visible) {
                    cards.add(t.isFaceDown() && t.getController() != viewer ? "face-down card"
                            : z == ZoneType.Battlefield ? nameOf(t) + " (" + t.getId() + ")" : nameOf(t));
                }
            }
            if (!cards.isEmpty()) {
                out.put("cards", namesJson(cards));
            }
            final List<String> named = own ? c.getNamedCards() : v.getNamedCard();
            if (named != null && !named.isEmpty()) {
                out.put("named", namesJson(new ArrayList<>(named)));
            }
            final String mode = own ? c.getChosenMode() : v.getChosenMode();
            if (mode != null && !mode.isEmpty()) {
                out.put("mode", quote(mode));
            }
            final Object dir = own ? c.getChosenDirection() : v.getChosenDirection();
            if (dir != null) {
                out.put("direction", quote(String.valueOf(dir)));
            }
            final Object evenOdd = own ? c.getChosenEvenOdd() : v.getChosenEvenOdd();
            if (evenOdd != null) {
                out.put("evenOdd", quote(String.valueOf(evenOdd)));
            }
            if (own && c.getChosenSector() != null) {
                out.put("sector", quote(c.getChosenSector()));
            }
            if (out.isEmpty()) {
                return null;
            }
            final StringBuilder sb = new StringBuilder("{");
            for (final Map.Entry<String, String> e : out.entrySet()) {
                sb.append(sb.length() > 1 ? "," : "").append(quote(e.getKey())).append(':').append(e.getValue());
            }
            return sb.append('}').toString();
        }

        private static String namesJson(final List<String> names) {
            final StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < names.size(); i++) {
                sb.append(i > 0 ? "," : "").append(quote(names.get(i)));
            }
            return sb.append(']').toString();
        }

        // ------------------------------------------------------------- JSON

        /** The misplay fields of one seat's result, each starting with a comma; null values if unknown. */
        String misplayJson(final int seat, final boolean available) {
            if (!available || !finished) {
                return ",\"endHand\":null,\"endHandLands\":null,\"idleOwn\":null,\"idleOpp\":null,"
                        + "\"counter\":null,\"removal\":null,\"roles\":null";
            }
            try {
                final StringBuilder sb = new StringBuilder(512);
                sb.append(",\"endHand\":").append(countsJson(endHand.get(seat)));
                sb.append(",\"endHandLands\":").append(endHandLands[seat]);
                sb.append(",\"idleOwn\":").append(countsJson(idleOwn.get(seat)));
                sb.append(",\"idleOpp\":").append(countsJson(idleOpp.get(seat)));
                sb.append(",\"counter\":{");
                boolean first = true;
                for (final Map.Entry<String, int[]> e : counter.get(seat).entrySet()) {
                    final int[] v = e.getValue();
                    sb.append(first ? "" : ",").append(quote(e.getKey()))
                            .append(":{\"passed\":").append(v[0]).append(",\"passedMaxMv\":").append(v[1])
                            .append(",\"cast\":").append(v[2]).append(",\"targets\":").append(v[3])
                            .append(",\"targetMv\":").append(v[4]).append('}');
                    first = false;
                }
                sb.append("},\"removal\":{");
                first = true;
                for (final Map.Entry<String, double[]> e : removal.get(seat).entrySet()) {
                    final double[] v = e.getValue();
                    sb.append(first ? "" : ",").append(quote(e.getKey()))
                            .append(":{\"casts\":").append((int) v[0]).append(",\"own\":").append((int) v[1])
                            .append(",\"poor\":").append((int) v[2])
                            .append(",\"quality\":").append(Math.round(v[3] * 1000) / 1000.0).append('}');
                    first = false;
                }
                sb.append("},\"roles\":{");
                first = true;
                for (final Map.Entry<String, Set<String>> e : roles.get(seat).entrySet()) {
                    sb.append(first ? "" : ",").append(quote(e.getKey())).append(":[");
                    boolean firstTag = true;
                    for (final String tag : e.getValue()) {
                        sb.append(firstTag ? "" : ",").append(quote(tag));
                        firstTag = false;
                    }
                    sb.append(']');
                    first = false;
                }
                return sb.append('}').toString();
            } catch (final Throwable t) {
                ignored(t);
                return misplayJson(seat, false);
            }
        }
    }

    // ------------------------------------------------------------ LLM pilot (job field decide=)

    /**
     * The in-game step of the LLM pilot (docs/llm-pilot-plan.md, "Stage 0 design"). With decide=SEATS:KINDS the
     * tracker's decision snapshots are taken as usual; at each close decision of a deciding seat the answer is looked
     * up in the game's answers file (answers=PATH, one line per decision: KEY, HASH, PAYLOAD). An unanswered close
     * decision stops the game (status "pending", the case is in the result); an answer whose decision line hashes
     * differently stops it as "diverged". An answer is carried out by PilotController; whatever cannot be carried out
     * falls back to Forge's choice and is logged. dry=1 never stops: it records every decision with its close flag
     * and hash (for the close-filter cross-check, the replay test and counting decisions).
     */
    static final class Pilot {
        static final Set<String> KINDS = new HashSet<>(Arrays.asList("mulligan", "main", "attack", "block", "counter", "endstep"));

        final Set<Integer> seats = new HashSet<>();
        final Set<String> kinds = new HashSet<>();
        final Map<String, String[]> answers = new HashMap<>();
        final boolean dry;
        String payLand = "";
        Game game;
        Tracker tracker;
        List<String> deckNames = Collections.emptyList();
        boolean stop = false;
        private boolean halted = false;
        String pendingJson = null;
        String diverged = null;
        final List<Entry> entries = new ArrayList<>();
        final Order[] main = new Order[8];
        final Order[] endstep = new Order[8];
        final Order[] attack = new Order[8];
        final Order[] block = new Order[8];
        final Order[] mulligan = new Order[8];
        final List<Order> counters = new ArrayList<>();

        /** One decision reached: where it came from and what became of its answer. */
        static final class Entry {
            final String key;
            final String kind;
            final int seat;
            final boolean close;
            final String hash;
            boolean answered = false;
            final List<String> fallbacks = new ArrayList<>();

            Entry(final String key, final String kind, final int seat, final boolean close, final String hash) {
                this.key = key;
                this.kind = kind;
                this.seat = seat;
                this.close = close;
                this.hash = hash;
            }

            String json() {
                final List<String> fb = new ArrayList<>();
                for (final String f : fallbacks) {
                    fb.add(quote(f));
                }
                return "{\"key\":" + quote(key) + ",\"kind\":" + quote(kind) + ",\"seat\":" + seat + ",\"close\":" + close
                        + ",\"hash\":" + quote(hash) + ",\"answered\":" + answered + ",\"fallbacks\":[" + String.join(",", fb) + "]}";
            }
        }

        /** A spell of a main or end step plan. */
        static final class Item {
            final String name;
            final String timing; // before, during, after; "" for an end step
            final String target; // card id, "opp", "me", or ""
            boolean done = false;
            boolean tried = false;

            Item(final String name, final String timing, final String target) {
                this.name = name;
                this.timing = timing;
                this.target = target;
            }
        }

        /** An answer being carried out. */
        static final class Order {
            final Entry entry;
            final String kind;
            final int seat;
            final int turn;
            int spellId = -1;
            // main, endstep
            String land = null; // null: Forge chooses; "-": no land; else the land's name
            boolean landDone = false;
            boolean landTried = false;
            final List<Item> items = new ArrayList<>();
            // counter
            boolean pass = false;
            String counterWith = null;
            boolean done = false;
            boolean tried = false;
            // attack: attacker id -> "opp" or a planeswalker's id; block: "blocker>attacker"
            final Map<Integer, String> attackers = new TreeMap<>();
            final Set<String> blocks = new TreeSet<>();
            // mulligan
            boolean keep = true;
            List<String> bottom = null;

            Order(final Entry entry, final String kind, final int seat, final int turn) {
                this.entry = entry;
                this.kind = kind;
                this.seat = seat;
                this.turn = turn;
            }

            void fallback(final String reason) {
                entry.fallbacks.add(reason);
            }
        }

        Pilot(final String decide, final String answersPath, final boolean dry) {
            this.dry = dry;
            final int colon = decide.indexOf(':');
            if (colon < 0) {
                throw new IllegalArgumentException("decide=" + decide + ": expected SEATS:KINDS");
            }
            for (final String s : decide.substring(0, colon).split(",")) {
                if (!s.isEmpty()) {
                    seats.add(Integer.parseInt(s.trim()));
                }
            }
            for (final String k : decide.substring(colon + 1).split(",")) {
                if (k.isEmpty()) {
                    continue;
                }
                if (!KINDS.contains(k)) {
                    throw new IllegalArgumentException("decide=" + decide + ": unknown kind \"" + k + "\" (known: " + KINDS + ")");
                }
                kinds.add(k);
            }
            if (answersPath != null && !answersPath.isEmpty() && new File(answersPath).isFile()) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        new java.io.FileInputStream(answersPath), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.isEmpty()) {
                            continue;
                        }
                        final String[] f = line.split("\t", 3);
                        if (f.length != 3) {
                            throw new IllegalArgumentException("answers file " + answersPath + ": bad line \"" + line + "\"");
                        }
                        answers.put(f[0], new String[] {f[1], f[2]});
                    }
                } catch (final java.io.IOException e) {
                    throw new IllegalArgumentException("cannot read answers file " + answersPath + ": " + e);
                }
            }
        }

        boolean decides(final int seat, final String kind) {
            return seats.contains(seat) && kinds.contains(kind);
        }

        boolean decidesSeat(final int seat) {
            return seats.contains(seat);
        }

        /** Ends the game at the first controller call after a stop was asked for. Returns whether the game is stopped. */
        boolean halt() {
            if (!stop) {
                return false;
            }
            if (!halted) {
                halted = true;
                try {
                    game.setGameOver(GameEndReason.Draw);
                } catch (final Throwable t) {
                    System.err.println("mtgsim: pilot could not end the game: " + t);
                }
            }
            return true;
        }

        static String sha256(final String s) {
            try {
                final byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
                final StringBuilder sb = new StringBuilder();
                for (final byte b : d) {
                    sb.append(String.format("%02x", b));
                }
                return sb.toString();
            } catch (final java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Records a decision; returns the answer's payload when it is to be carried out, else null (Forge decides). */
        private String decide(final String key, final String kind, final int seat, final String line, final boolean close) {
            final String hash = sha256(line);
            final Entry e = new Entry(key, kind, seat, close, hash);
            entries.add(e);
            if (!close || dry) {
                return null;
            }
            final String[] a = answers.get(key);
            if (a == null) {
                pendingJson = "{\"key\":" + quote(key) + ",\"hash\":" + quote(hash) + ",\"decision\":" + line + "}";
                stop = true;
                return null;
            }
            if (!"*".equals(a[0]) && !a[0].equals(hash)) {
                diverged = key;
                stop = true;
                return null;
            }
            e.answered = true;
            return "forge".equals(a[1]) ? null : a[1];
        }

        Entry lastEntry() {
            return entries.get(entries.size() - 1);
        }

        // ---------------------------------------------------------- the close filter (make_cases.close_spot)

        static int handCmc(final Card c) {
            final IPaperCard paper = c.getPaperCard();
            if (paper == null || paper.getRules() == null) {
                return c.getCMC();
            }
            final forge.card.CardRules rules = paper.getRules();
            final int main = rules.getMainPart().getManaCost().getCMC();
            if (rules.getSplitType() == forge.card.CardSplitType.Split && rules.getOtherPart() != null) {
                return Math.min(main, rules.getOtherPart().getManaCost().getCMC());
            }
            return main;
        }

        static boolean handLand(final Card c) {
            final IPaperCard paper = c.getPaperCard();
            if (paper == null || paper.getRules() == null) {
                return c.isLand();
            }
            return paper.getRules().getMainPart().getType().isLand();
        }

        private static int untappedCreatures(final Player p) {
            int n = 0;
            if (p == null) {
                return 0;
            }
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                if (!c.isPhasedOut() && c.isCreature() && !c.isTapped()) {
                    n++;
                }
            }
            return n;
        }

        private Player opponentOf(final Player me) {
            for (final Player p : game.getRegisteredPlayers()) {
                if (p != me && tracker.seatOfPlayer(p) >= 0) {
                    return p;
                }
            }
            return null;
        }

        /** count: the attack's candidates, the attackers of a block; -1 otherwise. */
        boolean isClose(final String kind, final Player p, final int count) {
            switch (kind) {
                case "main": {
                    if (game.getPhaseHandler().getTurn() < 2) {
                        return false;
                    }
                    boolean landInHand = false;
                    for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                        landInHand |= handLand(c);
                    }
                    final int mana = Tracker.manaUnits(p).size() + (landInHand && p.getLandsPlayedThisTurn() == 0 ? 1 : 0);
                    final Set<String> options = new HashSet<>();
                    for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                        if (!handLand(c) && handCmc(c) <= mana) {
                            options.add(Tracker.nameOf(c));
                        }
                    }
                    return options.size() >= 2;
                }
                case "attack":
                    return count >= 2 || untappedCreatures(opponentOf(p)) > 0;
                case "block": {
                    final int mine = untappedCreatures(p);
                    return mine > 0 && (mine >= 2 || count >= 2);
                }
                case "counter":
                case "endstep":
                    return true;
                default:
                    return false;
            }
        }

        // ---------------------------------------------------------- decision points

        /** Called by the tracker for every snapshot it adds (not mulligans). */
        void onSnapshot(final String kind, final Player p, final int seat, final int n, final String line, final int count,
                        final int spellId) {
            if (stop || p == null || !decides(seat, kind) || "mulligan".equals(kind)) {
                return;
            }
            final boolean close = isClose(kind, p, count);
            final String payload = decide("n" + n, kind, seat, line, close);
            if (payload == null) {
                return;
            }
            final Order o = new Order(lastEntry(), kind, seat, game.getPhaseHandler().getTurn());
            try {
                parse(o, payload);
            } catch (final RuntimeException e) {
                o.fallback("bad answer \"" + payload + "\": " + e.getMessage());
                return;
            }
            switch (kind) {
                case "main": main[seat] = o; break;
                case "endstep": endstep[seat] = o; break;
                case "attack": attack[seat] = o; break;
                case "block": block[seat] = o; break;
                case "counter":
                    o.spellId = spellId;
                    counters.add(o);
                    break;
                default: break;
            }
        }

        /** A mulligan decision of a deciding seat (taken in mulliganKeepHand, as the tracker's comes too late). */
        Order onMulligan(final Player p, final int seat, final boolean onThePlay, final int cardsToReturn) {
            if (stop) {
                return null;
            }
            int lands = 0;
            for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                if (handLand(c)) {
                    lands++;
                }
            }
            final boolean close = lands == 2 || lands == 5 || cardsToReturn > 0;
            final String key = "m" + seat + "." + cardsToReturn;
            final String opponentDeck = seat == 0 && deckNames.size() > 1 ? deckNames.get(1) : seat > 0 ? deckNames.get(0) : null;
            final String line = "{\"type\":\"decision\",\"game\":" + quote(tracker.snapGame) + ",\"n\":" + quote(key)
                    + ",\"kind\":\"mulligan\",\"seat\":" + seat
                    + ",\"deck\":" + quote(seat < deckNames.size() ? deckNames.get(seat) : null)
                    + ",\"opponentDeck\":" + quote(opponentDeck)
                    + ",\"state\":" + tracker.stateJson(p)
                    + ",\"context\":{\"mulligansSoFar\":" + cardsToReturn + ",\"onThePlay\":" + onThePlay + "}}";
            final String payload = decide(key, "mulligan", seat, line, close);
            if (payload == null) {
                return null;
            }
            final Order o = new Order(lastEntry(), "mulligan", seat, 0);
            try {
                parse(o, payload);
            } catch (final RuntimeException e) {
                o.fallback("bad answer \"" + payload + "\": " + e.getMessage());
                return null;
            }
            return o;
        }

        /** The payload grammar (docs/llm-pilot-plan.md, "Answer format"); throws on anything else. */
        static void parse(final Order o, final String payload) {
            switch (o.kind) {
                case "mulligan":
                    if ("mulligan".equals(payload)) {
                        o.keep = false;
                    } else if ("keep".equals(payload)) {
                        o.keep = true;
                    } else if (payload.startsWith("keep|bottom=")) {
                        o.keep = true;
                        o.bottom = new ArrayList<>();
                        for (final String n : payload.substring("keep|bottom=".length()).split(";")) {
                            if (!n.isEmpty()) {
                                o.bottom.add(n);
                            }
                        }
                    } else {
                        throw new IllegalArgumentException("not a mulligan answer");
                    }
                    return;
                case "attack":
                    if (!payload.startsWith("attack=")) {
                        throw new IllegalArgumentException("not an attack answer");
                    }
                    for (final String it : payload.substring(7).split(";")) {
                        if (it.isEmpty()) {
                            continue;
                        }
                        final String[] f = it.split(">", 2);
                        if (f.length != 2 || !("opp".equals(f[1]) || f[1].matches("\\d+"))) {
                            throw new IllegalArgumentException("bad attacker \"" + it + "\"");
                        }
                        o.attackers.put(Integer.parseInt(f[0]), f[1]);
                    }
                    return;
                case "block":
                    if (!payload.startsWith("block=")) {
                        throw new IllegalArgumentException("not a block answer");
                    }
                    for (final String it : payload.substring(6).split(";")) {
                        if (it.isEmpty()) {
                            continue;
                        }
                        if (!it.matches("\\d+>\\d+")) {
                            throw new IllegalArgumentException("bad block \"" + it + "\"");
                        }
                        o.blocks.add(it);
                    }
                    return;
                case "counter":
                    if ("pass".equals(payload)) {
                        o.pass = true;
                    } else if (payload.startsWith("counter=") && payload.length() > 8) {
                        o.counterWith = payload.substring(8);
                    } else {
                        throw new IllegalArgumentException("not a counter answer");
                    }
                    return;
                case "main":
                case "endstep":
                    for (final String part : payload.split("\\|", -1)) {
                        if (part.startsWith("land=") && "main".equals(o.kind)) {
                            o.land = part.substring(5);
                            if (o.land.isEmpty()) {
                                throw new IllegalArgumentException("empty land");
                            }
                        } else if (part.startsWith("cast=")) {
                            for (final String it : part.substring(5).split(";")) {
                                if (it.isEmpty()) {
                                    continue;
                                }
                                final String[] f = it.split("@", -1);
                                if (f.length != 3 || f[0].isEmpty()) {
                                    throw new IllegalArgumentException("bad cast \"" + it + "\"");
                                }
                                if ("main".equals(o.kind) && !Arrays.asList("before", "during", "after").contains(f[1])) {
                                    throw new IllegalArgumentException("bad timing \"" + f[1] + "\"");
                                }
                                if ("endstep".equals(o.kind) && !f[1].isEmpty()) {
                                    throw new IllegalArgumentException("an end step cast has no timing");
                                }
                                o.items.add(new Item(f[0], f[1], f[2]));
                            }
                        } else {
                            throw new IllegalArgumentException("bad part \"" + part + "\"");
                        }
                    }
                    return;
                default:
                    throw new IllegalArgumentException("kind " + o.kind);
            }
        }

        // ---------------------------------------------------------- bookkeeping from the tracker's events

        void onCast(final int seat, final String name, final SpellAbility sa) {
            if (seat < 0) {
                return;
            }
            final Order w = window(seat);
            if (w != null) {
                for (final Item it : w.items) {
                    if (!it.done && it.name.equals(name)) {
                        it.done = true;
                        break;
                    }
                }
            }
            for (final Order o : counters) {
                if (o.seat == seat && !o.done && counters(sa, o.spellId)) {
                    o.done = true;
                }
            }
        }

        void onLand(final int seat, final String name) {
            final Order w = seat < 0 ? null : window(seat);
            if (w != null && w.land != null && w.land.equals(name)) {
                w.landDone = true;
            }
        }

        static boolean counters(final SpellAbility sa, final int spellId) {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() == ApiType.Counter && s.getTargets() != null) {
                    for (final SpellAbility t : s.getTargets().getTargetSpells()) {
                        if (t.getId() == spellId) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        static boolean isCounter(final SpellAbility sa) {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.getApi() == ApiType.Counter) {
                    return true;
                }
            }
            return false;
        }

        /** The main or end step plan of this seat that covers the current moment, or null. */
        Order window(final int seat) {
            final int turn = game.getPhaseHandler().getTurn();
            final PhaseType ph = game.getPhaseHandler().getPhase();
            final Order m = main[seat];
            if (m != null && m.turn == turn) {
                return m;
            }
            final Order e = endstep[seat];
            if (e != null && e.turn == turn && ph == PhaseType.END_OF_TURN) {
                return e;
            }
            return null;
        }

        /**
         * Logs the answers that never came due: a declaration the engine did not ask for (no creature could attack or
         * block), a counter whose spell left the stack before the player could act, a plan's forced items whose window
         * closed (the game ended, or the phase never came). Called as each phase begins and when the game is over.
         */
        void closeOut(final PhaseType phase, final boolean gameOver) {
            final int turn = game.getPhaseHandler().getTurn();
            for (int seat = 0; seat < main.length; seat++) {
                final Order a = attack[seat];
                if (a != null && (gameOver || a.turn != turn || phase != PhaseType.COMBAT_DECLARE_ATTACKERS)) {
                    a.fallback("not asked to declare attackers" + (gameOver ? " (the game ended)" : ""));
                    attack[seat] = null;
                }
                final Order b = block[seat];
                if (b != null && (gameOver || b.turn != turn || phase != PhaseType.COMBAT_DECLARE_BLOCKERS)) {
                    if (!b.blocks.isEmpty()) {
                        b.fallback("not asked to declare blockers (no creature could block)"
                                + (gameOver ? " (the game ended)" : ""));
                    }
                    block[seat] = null;
                }
                final Order m = main[seat];
                if (m != null && (gameOver || m.turn != turn)) {
                    for (final Item it : m.items) {
                        if (!it.done && !it.tried && !"during".equals(it.timing)) {
                            m.fallback("cast " + it.name + ": never due (" + (gameOver ? "the game ended" : "the turn ended") + ")");
                        }
                    }
                    if (m.land != null && !"-".equals(m.land) && !m.landDone && !m.landTried) {
                        m.fallback("land " + m.land + ": never due (" + (gameOver ? "the game ended" : "the turn ended") + ")");
                    }
                    main[seat] = null;
                }
                final Order e = endstep[seat];
                if (e != null && (gameOver || e.turn != turn || phase != PhaseType.END_OF_TURN)) {
                    for (final Item it : e.items) {
                        if (!it.done && !it.tried) {
                            e.fallback("cast " + it.name + ": never due (" + (gameOver ? "the game ended" : "the step ended") + ")");
                        }
                    }
                    endstep[seat] = null;
                }
            }
            for (int i = counters.size() - 1; i >= 0; i--) {
                final Order o = counters.get(i);
                boolean onStack = false;
                if (!gameOver) {
                    for (final SpellAbilityStackInstance si : game.getStack()) {
                        onStack |= si.getSpellAbility() != null && si.getSpellAbility().getId() == o.spellId;
                    }
                }
                if (!onStack) {
                    if (o.counterWith != null && !o.done && !o.tried) {
                        o.fallback("counter with " + o.counterWith + ": the spell left the stack before the player could act");
                    }
                    counters.remove(i);
                }
            }
        }

        Order current(final Order[] orders, final int seat) {
            final Order o = orders[seat];
            return o != null && o.turn == game.getPhaseHandler().getTurn() ? o : null;
        }
    }

    /** Forge's AI lobby player whose in-game controller is a {@link PilotController}; made exactly as Forge makes its own. */
    static final class PilotLobby extends forge.ai.LobbyPlayerAi {
        private final Pilot pilot;
        private final int seat;

        PilotLobby(final forge.ai.LobbyPlayerAi base, final Pilot pilot, final int seat) {
            super(base.getName(), null);
            setAiProfile(base.getAiProfile());
            setAvatarIndex(base.getAvatarIndex());
            setSleeveIndex(base.getSleeveIndex());
            this.pilot = pilot;
            this.seat = seat;
        }

        @Override
        public Player createIngamePlayer(final Game game, final int id) {
            final Player ai = new Player(getName(), game, id);
            final PilotController c = new PilotController(game, ai, this, pilot, seat);
            c.getAi().setUseSimulation(null);
            ai.setFirstController(c);
            return ai;
        }
    }

    /**
     * Forge's AI controller with the pilot's answers carried out on top. Forge always decides first (so an answer equal
     * to Forge's choice changes nothing, not even the random stream); a different answer then replaces it where legal.
     */
    static final class PilotController extends forge.ai.PlayerControllerAi {
        private final Pilot pilot;
        private final int seat;
        private static Method chooseFromList;
        private boolean insideKeep = false;

        PilotController(final Game game, final Player p, final LobbyPlayer lp, final Pilot pilot, final int seat) {
            super(game, p, lp);
            this.pilot = pilot;
            this.seat = seat;
        }

        /*
         * Mulligans. In this Forge the London bottoming happens inside mulligan(), right after the new seven are drawn
         * and before the next keep question (LondonMulligan.mulliganDraw calls tuckCardsViaMulligan). So the first
         * hand's decision (key m<seat>.0) is taken in mulliganKeepHand, and every later one (m<seat>.<k>: which k cards
         * go to the bottom, then keep or mulligan) when its tuck is asked for, with the seven-card hand: the state the
         * tracker's mulligan snapshot also shows. Its keep-or-mulligan half is then returned by mulliganKeepHand.
         */
        @Override
        public boolean mulliganKeepHand(final Player firstPlayer, final int cardsToReturn) {
            if (pilot.halt()) {
                return true;
            }
            // Forge's own keep rule may judge the hand with tuckCardsViaMulligan: no answer may apply inside it.
            insideKeep = true;
            final boolean forge;
            try {
                forge = super.mulliganKeepHand(firstPlayer, cardsToReturn);
            } finally {
                insideKeep = false;
            }
            if (!pilot.decides(seat, "mulligan")) {
                return forge;
            }
            if (cardsToReturn > 0) {
                final Pilot.Order o = pilot.mulligan[seat]; // taken when the cards were bottomed
                pilot.mulligan[seat] = null;
                return o == null ? forge : o.keep;
            }
            final Pilot.Order o = pilot.onMulligan(player, seat, firstPlayer == player, cardsToReturn);
            if (pilot.halt()) {
                return true;
            }
            return o == null ? forge : o.keep;
        }

        @Override
        public forge.game.card.CardCollectionView tuckCardsViaMulligan(final forge.game.card.CardCollectionView hand,
                                                                       final int cardsToReturn) {
            final List<Card> before = new ArrayList<>(player.getCardsIn(ZoneType.Hand));
            final forge.game.card.CardCollectionView forge = super.tuckCardsViaMulligan(hand, cardsToReturn);
            if (insideKeep || cardsToReturn <= 0 || pilot.halt() || !pilot.decides(seat, "mulligan")) {
                return forge;
            }
            final Pilot.Order o = pilot.onMulligan(player, seat, player.getGame().getStartingPlayer() == player,
                    cardsToReturn);
            pilot.mulligan[seat] = o;
            if (pilot.halt() || o == null || !o.keep) {
                return forge; // a mulligan: this hand goes back whatever is bottomed
            }
            if (o.bottom == null) {
                o.fallback("keep without the cards to bottom: Forge chose them");
                return forge;
            }
            final List<String> forgeNames = new ArrayList<>();
            for (final Card c : forge) {
                forgeNames.add(Tracker.nameOf(c));
            }
            final List<String> want = new ArrayList<>(o.bottom);
            Collections.sort(forgeNames);
            Collections.sort(want);
            if (forgeNames.equals(want)) {
                return forge;
            }
            if (want.size() != cardsToReturn) {
                o.fallback("bottom names " + want.size() + " cards, " + cardsToReturn + " are needed: Forge chose them");
                return forge;
            }
            final forge.game.card.CardCollection out = new forge.game.card.CardCollection();
            for (final String name : o.bottom) {
                Card found = null;
                for (final Card c : before) {
                    if (!out.contains(c) && Tracker.nameOf(c).equals(name)) {
                        found = c;
                        break;
                    }
                }
                if (found == null) {
                    o.fallback("bottom card not in hand: " + name + "; Forge chose them");
                    return forge;
                }
                out.add(found);
            }
            return out;
        }

        @Override
        public void declareAttackers(final Player attacker, final Combat combat) {
            if (pilot.halt()) {
                return;
            }
            super.declareAttackers(attacker, combat);
            final Pilot.Order o = pilot.current(pilot.attack, seat);
            if (o == null || attacker != player) {
                return;
            }
            pilot.attack[seat] = null;
            final Map<Card, GameEntity> forge = new java.util.LinkedHashMap<>();
            final Map<Integer, String> forgeKeys = new TreeMap<>();
            for (final Card c : combat.getAttackers()) {
                if (c.getController() == player) {
                    final GameEntity d = combat.getDefenderByAttacker(c);
                    forge.put(c, d);
                    forgeKeys.put(c.getId(), d instanceof Player ? "opp" : String.valueOf(d.getId()));
                }
            }
            if (forgeKeys.equals(o.attackers)) {
                return;
            }
            for (final Card c : forge.keySet()) {
                combat.removeFromCombat(c);
            }
            for (final Map.Entry<Integer, String> e : o.attackers.entrySet()) {
                final Card c = player.getGame().findById(e.getKey());
                GameEntity d = null;
                for (final GameEntity ge : combat.getDefenders()) {
                    if ("opp".equals(e.getValue()) ? ge instanceof Player && ge != player
                            : ge instanceof Card && String.valueOf(ge.getId()).equals(e.getValue())) {
                        d = ge;
                        break;
                    }
                }
                if (c == null || c.getController() != player || !c.isInPlay() || d == null || !CombatUtil.canAttack(c, d)) {
                    o.fallback("attacker " + e.getKey() + ">" + e.getValue() + " cannot attack: left out");
                    continue;
                }
                combat.addAttacker(c, d);
            }
            if (!CombatUtil.validateAttackers(combat)) {
                for (final Card c : new ArrayList<>(combat.getAttackers())) {
                    if (c.getController() == player) {
                        combat.removeFromCombat(c);
                    }
                }
                for (final Map.Entry<Card, GameEntity> e : forge.entrySet()) {
                    combat.addAttacker(e.getKey(), e.getValue());
                }
                o.fallback("attack is not a legal declaration: Forge's attack");
            }
        }

        @Override
        public void declareBlockers(final Player defender, final Combat combat) {
            if (pilot.halt()) {
                return;
            }
            super.declareBlockers(defender, combat);
            final Pilot.Order o = pilot.current(pilot.block, seat);
            if (o == null || defender != player) {
                return;
            }
            pilot.block[seat] = null;
            final List<Card[]> forge = new ArrayList<>();
            final Set<String> forgeKeys = new TreeSet<>();
            for (final Card b : combat.getAllBlockers()) {
                if (b.getController() != player) {
                    continue;
                }
                for (final Card a : combat.getAttackersBlockedBy(b)) {
                    forge.add(new Card[] {b, a});
                    forgeKeys.add(b.getId() + ">" + a.getId());
                }
            }
            if (forgeKeys.equals(o.blocks)) {
                return;
            }
            for (final Card[] ba : forge) {
                combat.undoBlockingAssignment(ba[0]);
            }
            for (final String it : o.blocks) {
                final String[] f = it.split(">");
                final Card b = player.getGame().findById(Integer.parseInt(f[0]));
                final Card a = player.getGame().findById(Integer.parseInt(f[1]));
                if (b == null || a == null || b.getController() != player || !combat.getAttackers().contains(a)
                        || !CombatUtil.canBlock(a, b, combat)) {
                    o.fallback("block " + it + " is not possible: left out");
                    continue;
                }
                combat.addBlocker(a, b);
            }
            if (CombatUtil.validateBlocks(combat, player) != null) {
                for (final Card b : new ArrayList<>(combat.getAllBlockers())) {
                    if (b.getController() == player) {
                        combat.undoBlockingAssignment(b);
                    }
                }
                for (final Card[] ba : forge) {
                    combat.addBlocker(ba[1], ba[0]);
                }
                o.fallback("blocks are not a legal declaration: Forge's blocks");
            }
        }

        @Override
        public List<SpellAbility> chooseSpellAbilityToPlay() {
            if (pilot.halt()) {
                return null;
            }
            final List<SpellAbility> chosen = super.chooseSpellAbilityToPlay();
            if (pilot.halt()) {
                return null;
            }
            if (!pilot.decidesSeat(seat)) {
                return chosen;
            }
            try {
                return filter(chosen);
            } catch (final RuntimeException e) {
                System.err.println("mtgsim: pilot ignored " + e + (e.getStackTrace().length > 0 ? " at " + e.getStackTrace()[0] : ""));
                return chosen;
            }
        }

        /**
         * "As this land enters, you may pay 2 life" (payland=). Forge pays only when a card in hand costs exactly the
         * number of lands, whatever the plan says; a plan that needs the land's mana this turn then fails. With the
         * option on, the life is paid when the plan's uncast spells cost more than the mana available without the land.
         */
        @Override
        public boolean payCostToPreventEffect(final forge.game.cost.Cost cost, final SpellAbility sa, final boolean alreadyPaid,
                                              final forge.util.collect.FCollectionView<Player> allPayers) {
            if (!pilot.payLand.isEmpty() && sa.hasParam("ETB") && sa.getHostCard().isLand()
                    && cost.hasSpecificCostType(forge.game.cost.CostPayLife.class) && planNeedsLand()
                    && player.getLife() > 3 && forge.ai.ComputerUtilCost.canPayCost(cost, sa, player, true)) {
                return new forge.game.cost.CostPayment(cost, sa).payComputerCosts(new forge.ai.AiCostDecision(player, sa, true));
            }
            return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        }

        private boolean planNeedsLand() {
            final Pilot.Order o = pilot.window(seat);
            if (o == null || !"main".equals(o.kind) || !("all".equals(pilot.payLand) || o.entry.key.equals(pilot.payLand))) {
                return false;
            }
            int need = 0;
            final List<Card> hand = new ArrayList<>(player.getCardsIn(ZoneType.Hand));
            for (final Pilot.Item it : o.items) {
                if (it.done) {
                    continue;
                }
                for (final Card c : hand) {
                    if (Tracker.nameOf(c).equals(it.name)) {
                        need += c.getCMC();
                        hand.remove(c);
                        break;
                    }
                }
            }
            return need > forge.ai.ComputerUtilMana.getAvailableManaEstimate(player, true);
        }

        private static List<SpellAbility> one(final SpellAbility sa) {
            final List<SpellAbility> l = new ArrayList<>();
            l.add(sa);
            return l;
        }

        private List<SpellAbility> filter(final List<SpellAbility> chosen) {
            final Game game = player.getGame();
            if (!game.getStack().isEmpty()) {
                return respond(chosen);
            }
            final Pilot.Order o = pilot.window(seat);
            if (o == null) {
                return chosen;
            }
            if (chosen != null && !chosen.isEmpty()) {
                boolean ok = true;
                for (final SpellAbility sa : chosen) {
                    ok &= allowed(o, sa);
                }
                if (ok) {
                    retarget(o, chosen);
                    return chosen;
                }
                if (chosen.size() == 1 && chosen.get(0).isLandAbility() && o.land != null && !"-".equals(o.land)) {
                    final SpellAbility land = landAbility(o.land);
                    if (land != null) {
                        return one(land);
                    }
                    o.fallback("land " + o.land + " cannot be played: Forge's land");
                    o.land = null;
                    return chosen;
                }
                final SpellAbility again = chooseAgain(o, null);
                if (again != null) {
                    return one(again);
                }
            }
            return force(o);
        }

        /** Whether the plan lets the AI play this now. */
        private boolean allowed(final Pilot.Order o, final SpellAbility sa) {
            if (sa.isLandAbility()) {
                if (o.land == null || o.landDone) {
                    return o.land == null || !"-".equals(o.land);
                }
                return !"-".equals(o.land) && o.land.equals(Tracker.nameOf(sa.getHostCard()));
            }
            if (sa.isSpell()) {
                final String name = Tracker.nameOf(sa.getHostCard());
                for (final Pilot.Item it : o.items) {
                    if (!it.done && it.name.equals(name)) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }

        /** Forge's own ranking over what the plan (and, for a response, a counter "pass") still allows; null to pass. */
        private SpellAbility chooseAgain(final Pilot.Order o, final Pilot.Order pass) {
            final Game game = player.getGame();
            final List<SpellAbility> all = forge.ai.ComputerUtilAbility.getSpellAbilities(
                    forge.ai.ComputerUtilAbility.getAvailableCards(game, player), player);
            final List<SpellAbility> list = new ArrayList<>();
            for (final SpellAbility sa : all) {
                if (sa.isLandAbility()) {
                    continue;
                }
                if (o != null && sa.isSpell() && !allowed(o, sa)) {
                    continue;
                }
                if (pass != null && Pilot.isCounter(sa)) {
                    continue;
                }
                list.add(sa);
            }
            if (list.isEmpty()) {
                return null;
            }
            try {
                if (chooseFromList == null) {
                    chooseFromList = forge.ai.AiController.class.getDeclaredMethod("chooseSpellAbilityToPlayFromList",
                            List.class, boolean.class);
                    chooseFromList.setAccessible(true);
                }
                final SpellAbility sa = (SpellAbility) chooseFromList.invoke(getAi(), list, true);
                if (sa == null || (o != null && !allowed(o, sa)) || (pass != null && Pilot.counters(sa, pass.spellId))) {
                    return null;
                }
                return sa;
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("AiController.chooseSpellAbilityToPlayFromList: " + e, e);
            }
        }

        /** The AI passes with an empty stack: cast what the plan says must be cast by now (each item is tried once). */
        private List<SpellAbility> force(final Pilot.Order o) {
            final PhaseType ph = player.getGame().getPhaseHandler().getPhase();
            final List<Pilot.Item> due = new ArrayList<>();
            if ("main".equals(o.kind)) {
                if (ph != PhaseType.MAIN1 && ph != PhaseType.MAIN2 || !player.getGame().getPhaseHandler().isPlayerTurn(player)) {
                    return null;
                }
                for (final Pilot.Item it : o.items) {
                    if (!it.done && !it.tried && ("before".equals(it.timing) || ph == PhaseType.MAIN2 && "after".equals(it.timing))) {
                        due.add(it);
                    }
                }
                final boolean landDue = o.land != null && !"-".equals(o.land) && !o.landDone && !o.landTried;
                if (landDue && (ph == PhaseType.MAIN2 || !due.isEmpty())) {
                    o.landTried = true;
                    final SpellAbility land = landAbility(o.land);
                    if (land != null) {
                        return one(land);
                    }
                    o.fallback("land " + o.land + " cannot be played");
                }
            } else if ("endstep".equals(o.kind)) {
                if (ph != PhaseType.END_OF_TURN) {
                    return null;
                }
                for (final Pilot.Item it : o.items) {
                    if (!it.done && !it.tried) {
                        due.add(it);
                    }
                }
            }
            for (final Pilot.Item it : due) {
                it.tried = true;
                final String why = castable(it.name, it.target, -1);
                if (why == null) {
                    return one(lastCast);
                }
                o.fallback("cast " + it.name + ": " + why);
            }
            return null;
        }

        private SpellAbility lastCast;

        /** Builds a cast of the named hand card into lastCast; returns null when it can be cast, else the reason. */
        private String castable(final String name, final String target, final int counterSpellId) {
            Card card = null;
            for (final Card c : player.getCardsIn(ZoneType.Hand)) {
                if (Tracker.nameOf(c).equals(name)) {
                    card = c;
                    break;
                }
            }
            if (card == null) {
                return "not in hand";
            }
            String why = "no castable spell ability";
            for (final SpellAbility sa : card.getAllPossibleAbilities(player, true)) {
                if (!sa.isSpell() || sa.isLandAbility()) {
                    continue;
                }
                if (counterSpellId >= 0) {
                    if (sa.getApi() != ApiType.Counter || !sa.usesTargeting()) {
                        why = "not a targeted counterspell";
                        continue;
                    }
                    final SpellAbility spell = stackSpell(counterSpellId);
                    if (spell == null || !sa.canTarget(spell)) {
                        why = "cannot target the spell";
                        continue;
                    }
                    sa.resetTargets();
                    sa.getTargets().add(spell);
                } else if (usesTargeting(sa)) {
                    final GameObject t = resolveTarget(target);
                    final SpellAbility tsa = firstTargeting(sa);
                    if (t != null && tsa.canTarget(t)) {
                        tsa.resetTargets();
                        tsa.getTargets().add(t);
                        if (tsa != sa && !getAi().doTrigger(sa, true)) {
                            why = "no legal targets";
                            continue;
                        }
                    } else if (!getAi().doTrigger(sa, true) || !sa.isTargetNumberValid()) {
                        why = "no legal targets";
                        continue;
                    }
                }
                if (!forge.ai.ComputerUtilCost.canPayCost(sa, player, false)) {
                    why = "cannot pay the cost";
                    continue;
                }
                lastCast = sa;
                return null;
            }
            return why;
        }

        private static boolean usesTargeting(final SpellAbility sa) {
            return firstTargeting(sa) != null;
        }

        private static SpellAbility firstTargeting(final SpellAbility sa) {
            for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
                if (s.usesTargeting()) {
                    return s;
                }
            }
            return null;
        }

        private GameObject resolveTarget(final String target) {
            if (target == null || target.isEmpty()) {
                return null;
            }
            if ("me".equals(target)) {
                return player;
            }
            if ("opp".equals(target)) {
                for (final Player p : player.getGame().getRegisteredPlayers()) {
                    if (p != player) {
                        return p;
                    }
                }
                return null;
            }
            try {
                return player.getGame().findById(Integer.parseInt(target));
            } catch (final NumberFormatException e) {
                return null;
            }
        }

        /** A spell Forge chose that the plan names with a target: aim it at the plan's target when that is legal. */
        private void retarget(final Pilot.Order o, final List<SpellAbility> chosen) {
            for (final SpellAbility sa : chosen) {
                if (!sa.isSpell()) {
                    continue;
                }
                final String name = Tracker.nameOf(sa.getHostCard());
                for (final Pilot.Item it : o.items) {
                    if (it.done || !it.name.equals(name)) {
                        continue;
                    }
                    final SpellAbility tsa = firstTargeting(sa);
                    final GameObject t = resolveTarget(it.target);
                    if (tsa == null || t == null || tsa.getTargets() == null || tsa.getTargets().contains(t)) {
                        break;
                    }
                    if (tsa.canTarget(t)) {
                        tsa.resetTargets();
                        tsa.getTargets().add(t);
                    } else {
                        o.fallback("target " + it.target + " of " + name + " is not legal: Forge's target");
                    }
                    break;
                }
            }
        }

        private SpellAbility landAbility(final String name) {
            for (final Card c : player.getCardsIn(ZoneType.Hand)) {
                if (!Tracker.nameOf(c).equals(name)) {
                    continue;
                }
                for (final SpellAbility sa : c.getAllPossibleAbilities(player, true)) {
                    if (sa.isLandAbility() && player.canPlayLand(c, false, sa)) {
                        return sa;
                    }
                }
            }
            return null;
        }

        private SpellAbility stackSpell(final int id) {
            for (final SpellAbilityStackInstance si : player.getGame().getStack()) {
                if (si.getSpellAbility() != null && si.getSpellAbility().getId() == id) {
                    return si.getSpellAbility();
                }
            }
            return null;
        }

        /** With something on the stack only the counter answers apply. */
        private List<SpellAbility> respond(final List<SpellAbility> chosen) {
            for (final Pilot.Order o : pilot.counters) {
                if (o.seat != seat || o.done || stackSpell(o.spellId) == null) {
                    continue;
                }
                if (o.pass) {
                    if (chosen != null) {
                        for (final SpellAbility sa : chosen) {
                            if (Pilot.counters(sa, o.spellId)) {
                                final SpellAbility again = chooseAgain(null, o);
                                return again == null ? null : one(again);
                            }
                        }
                    }
                } else if (o.counterWith != null && !o.tried) {
                    if (chosen != null && !chosen.isEmpty()) {
                        return chosen; // the AI acts first; the counter is forced when it would pass
                    }
                    o.tried = true;
                    final String why = castable(o.counterWith, null, o.spellId);
                    if (why == null) {
                        return one(lastCast);
                    }
                    o.fallback("counter with " + o.counterWith + ": " + why);
                }
            }
            return chosen;
        }
    }

    // --------------------------------------------------------------- helpers

    private static void invokeIfPresent(final Object target, final String method) {
        try {
            target.getClass().getMethod(method).invoke(target);
        } catch (final ReflectiveOperationException ignored) {
            // optional API, absent on some Forge versions
        }
    }

    private static void setFieldIfPresent(final Object target, final String field, final Object value) {
        try {
            final Field f = target.getClass().getField(field);
            f.set(target, value);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalArgumentException("this Forge version does not support the requested AI mode (" + field + ")");
        }
    }

    private static String countsJson(final Map<String, Integer> counts) {
        final StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (final Map.Entry<String, Integer> e : counts.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(quote(e.getKey())).append(':').append(e.getValue());
        }
        return sb.append('}').toString();
    }

    private static String stackTrace(final Throwable t) {
        final StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        final String text = sw.toString();
        return text.length() > 4000 ? text.substring(0, 4000) : text;
    }

    static String quote(final String s) {
        if (s == null) {
            return "null";
        }
        final StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }
}

