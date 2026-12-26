"""Running games in parallel on a pool of long-lived Forge JVMs.

Starting Forge costs several seconds, so each worker process is started once and fed jobs over
stdin (see ``bridge/ForgeBridge.java`` for the protocol). Forge keeps global state, including
its random number generator, so one JVM plays one game at a time and parallelism comes from
running several JVMs.
"""

from __future__ import annotations

import json
import queue
import subprocess
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, List, Optional

from . import forge as forge_mod
from .forge import ForgeError, ForgeInstall

STARTUP_TIMEOUT = 300  # seconds to wait for a JVM to load the card database
RESULT_GRACE = 60  # seconds beyond the in-game timeout before a silent worker is declared hung

# Monte Carlo settings of a game or a seat. "fixed" is the search with a budget counted in rollouts
# instead of milliseconds (Forge patch 0020); "deep" is the same counted search with a larger budget
# (depth 8: more lines and rounds, about 3.6 times the rollouts). Those two are the only ones whose games replay from the seed.
MONTE_CARLO_MODES = ("off", "on", "max", "fixed", "deep")
COUNTED_MODES = ("fixed", "deep")
DEFAULT_TIMEOUT = 180  # seconds per game
# A "fixed" search is never cut short by the clock, so its games take as long as they take
# (VALIDATION.md, "Monte Carlo with a fixed budget"); a game stopped at the time limit is not a replay.
FIXED_TIMEOUT = 1800
MAX_START_FAILURES = 3


@dataclass
class Job:
    """One game. ``meta`` is carried through to the result untouched."""

    id: str
    seed: int
    decks: List[str]  # .dck paths in seat order
    timeout: int = DEFAULT_TIMEOUT
    game_format: str = "Constructed"
    monte_carlo: str = "off"  # one of MONTE_CARLO_MODES, for every seat
    log_path: str = ""
    # Decision snapshots (ForgeBridge "snap="): one JSON line per decision point with what the deciding player may
    # know and Forge's choice. Empty: none, and the job line is what it always was.
    snap_path: str = ""
    profiles: List[str] = field(default_factory=list)
    seat_monte_carlo: List[str] = field(default_factory=list)  # per seat; "" follows ``monte_carlo``
    # Games after the first of a best-of-three match (experiment.plan_match_game): seat 0 starts, and both seats
    # sideboard against the other's main deck. Left at their defaults, the job line is what it always was.
    first_seat: int = -1  # -1: the engine's coin flip; 0: seat 0 starts
    sideboard: bool = False
    plan_only: bool = False  # with ``sideboard``: only report the swaps, play nothing (status "plan")
    # The LLM pilot (tools/llm_pilot, ForgeBridge "decide="): "SEATS:KINDS", the game's answers file, and ``dry``
    # (record every decision with its close flag, never stop). Empty: off, and the job line is what it always was.
    decide: str = ""
    answers_path: str = ""
    dry: bool = False
    # With ``decide``: "all" or a decision's key. Pays the life for a land that may enter untapped when the answered plan
    # needs its mana (Forge decides it without looking at the plan). Empty: Forge decides, as in stages 1 and 2.
    pay_land: str = ""
    meta: dict = field(default_factory=dict)

    def uses_fixed_search(self) -> bool:
        """Whether any seat plays a counted Monte Carlo search, "fixed" or "deep" (a per-seat setting overrides the
        game's)."""
        seats = self.seat_monte_carlo or [""] * len(self.decks)
        return any((mode or self.monte_carlo) in COUNTED_MODES for mode in seats)

    def line(self) -> str:
        for mode in [self.monte_carlo] + [m for m in self.seat_monte_carlo if m]:
            if mode not in MONTE_CARLO_MODES:
                raise ValueError(f"unknown Monte Carlo setting {mode!r}")
        parts = [
            f"id={self.id}", f"seed={self.seed}", f"timeout={self.timeout}",
            f"format={self.game_format}", f"mc={self.monte_carlo}", f"log={self.log_path}",
        ]
        if self.snap_path:
            parts.append(f"snap={self.snap_path}")
        parts += [f"deck={d}" for d in self.decks]
        parts += [f"profile={p}" for p in self.profiles]
        if any(self.seat_monte_carlo):
            parts += [f"seatmc={m}" for m in self.seat_monte_carlo]
        if self.first_seat not in (-1, 0):
            raise ValueError(f"first_seat must be -1 or 0, not {self.first_seat!r}")
        if self.first_seat == 0:
            parts.append("first=0")
        if self.sideboard:
            parts.append("sideboard=1")
        if self.plan_only:
            if not self.sideboard:
                raise ValueError("plan_only needs sideboard")
            parts.append("planonly=1")
        if self.decide:
            parts.append(f"decide={self.decide}")
            if self.answers_path:
                parts.append(f"answers={self.answers_path}")
            if self.dry:
                parts.append("dry=1")
            if self.pay_land:
                parts.append(f"payland={self.pay_land}")
        elif self.answers_path or self.dry or self.pay_land:
            raise ValueError("answers_path, dry and pay_land need decide")
        for part in parts:
            if "\t" in part or "\n" in part:
                raise ValueError(f"job field may not contain tabs or newlines: {part!r}")
        return "\t".join(parts)


class _Worker:
    """One Forge JVM plus a thread that turns its stdout into a queue of parsed messages."""

    _EOF = object()

    def __init__(self, cmd: List[str], cwd: Path, env: dict, stderr_path: Path, expect_profiles: bool = False):
        self._cmd, self._cwd, self._env, self._stderr_path = cmd, cwd, env, stderr_path
        self._expect_profiles = expect_profiles
        self.proc: Optional[subprocess.Popen] = None
        self.info: dict = {}
        self._messages: "queue.Queue" = queue.Queue()
        self._stderr = None

    def start(self) -> None:
        self._stderr_path.parent.mkdir(parents=True, exist_ok=True)
        self._stderr = open(self._stderr_path, "ab")
        self.proc = subprocess.Popen(
            self._cmd, cwd=self._cwd, env=self._env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self._stderr,
            text=True, encoding="utf-8", errors="replace", bufsize=1,
        )
        threading.Thread(target=self._pump, args=(self.proc, self._messages), daemon=True).start()
        message = self._next(STARTUP_TIMEOUT)
        if not isinstance(message, dict) or message.get("type") != "ready":
            detail = message.get("error", "") if isinstance(message, dict) else ""
            self.stop()
            raise ForgeError(
                "A Forge worker failed to start" + (f": {detail.strip()[:600]}" if detail else "")
                + f" (see {self._stderr_path})."
            )
        if self._expect_profiles and not message.get("aiProfileDir"):
            # An old driver would ignore the folder and play every seat with Forge's own profiles.
            self.stop()
            raise ForgeError("The Forge driver did not load the run's AI profile folder; "
                             "delete ~/.mtgsim/bridge so it is recompiled.")
        self.info = message

    @classmethod
    def _pump(cls, proc: subprocess.Popen, out: "queue.Queue") -> None:
        try:
            for line in proc.stdout:  # type: ignore[union-attr]
                line = line.strip()
                if not line.startswith("{"):
                    continue
                try:
                    out.put(json.loads(line))
                except ValueError:
                    continue
        finally:
            out.put(cls._EOF)

    def _next(self, timeout: float):
        try:
            return self._messages.get(timeout=timeout)
        except queue.Empty:
            return None

    def alive(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def run(self, job: Job) -> dict:
        """Play one game. A worker that dies or goes silent yields a synthetic ``crash``/``hang`` result."""
        assert self.proc is not None and self.proc.stdin is not None
        try:
            self.proc.stdin.write(job.line() + "\n")
            self.proc.stdin.flush()
        except (BrokenPipeError, OSError):
            return {"type": "result", "id": job.id, "status": "crash", "winner": -1,
                    "error": "worker process was not accepting jobs"}
        message = self._next(job.timeout + RESULT_GRACE)
        if message is None:
            self.stop(kill=True)
            return {"type": "result", "id": job.id, "status": "hang", "winner": -1,
                    "error": "no result within the time limit; worker was killed"}
        if message is self._EOF:
            code = self.proc.poll()
            return {"type": "result", "id": job.id, "status": "crash", "winner": -1,
                    "error": f"worker process exited (code {code}); see {self._stderr_path}"}
        return message

    def stop(self, kill: bool = False) -> None:
        proc, self.proc = self.proc, None
        if proc is not None:
            try:
                if not kill and proc.poll() is None and proc.stdin:
                    proc.stdin.write("quit\n")
                    proc.stdin.flush()
                    proc.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                pass
            if proc.poll() is None:
                proc.kill()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    pass
            # Close the pipes ourselves: left to the garbage collector, flushing stdin of a
            # process that has already exited prints a spurious "Exception ignored" at exit.
            for stream in (proc.stdin, proc.stdout):
                try:
                    if stream is not None:
                        stream.close()
                except OSError:
                    pass
        if self._stderr is not None:
            self._stderr.close()
            self._stderr = None


def default_workers() -> int:
    import os

    return max(1, min(os.cpu_count() or 1, 8))


def run_jobs(
    install: ForgeInstall,
    jobs: List[Job],
    on_result: Callable[[Job, dict], Optional[Job]],
    workers: Optional[int] = None,
    heap: str = "2g",
    log_dir: Optional[Path] = None,
    profile_dir: Optional[Path] = None,
) -> dict:
    """Play every job, calling ``on_result(job, result)`` (serialised) as each game finishes.
    When ``on_result`` returns a Job, the same worker plays it next (a game whose setup depends on
    the last result needs no new JVM).

    ``profile_dir`` is the AI profile folder the JVMs load instead of Forge's own (every profile a
    job names must be in it). Returns information about the engine that played them (Forge and
    Java versions).
    """
    if not jobs:
        return {}
    classes = forge_mod.ensure_bridge(install)
    cmd = forge_mod.java_command(install, classes, heap=heap, profile_dir=profile_dir)
    env = forge_mod.java_env()
    log_dir = Path(log_dir) if log_dir else forge_mod.home_dir() / "logs"
    count = max(1, min(workers or default_workers(), len(jobs)))

    pending: "queue.Queue[Job]" = queue.Queue()
    for job in jobs:
        pending.put(job)

    lock = threading.Lock()
    stop = threading.Event()
    failures: List[BaseException] = []
    engine: dict = {}
    live: List[_Worker] = []

    def loop(index: int) -> None:
        worker: Optional[_Worker] = None
        start_failures = 0
        follow_up = None
        try:
            while not stop.is_set():
                job, follow_up = follow_up, None
                if job is None:
                    try:
                        job = pending.get_nowait()
                    except queue.Empty:
                        return
                while worker is None and not stop.is_set():
                    candidate = _Worker(cmd, install.workdir, env, log_dir / f"worker-{index}.log",
                                        expect_profiles=profile_dir is not None)
                    try:
                        candidate.start()
                    except ForgeError:
                        start_failures += 1
                        if start_failures >= MAX_START_FAILURES:
                            raise
                        time.sleep(1.0)
                        continue
                    worker = candidate
                    start_failures = 0
                    with lock:
                        live.append(worker)
                        engine.update({"forgeVersion": worker.info.get("forgeVersion"),
                                       "java": worker.info.get("java")})
                if worker is None:
                    return
                result = worker.run(job)
                if result.get("status") == "crash" and not job.meta.get("_retried"):
                    # The process may have died between games; that says nothing about this game,
                    # so give it one more try on a fresh worker before recording a crash.
                    job.meta["_retried"] = True
                    pending.put(job)
                    result = None
                if result is None or result.get("restart") or not worker.alive():
                    with lock:
                        if worker in live:
                            live.remove(worker)
                    worker.stop(kill=True)
                    worker = None
                if result is None:
                    continue
                with lock:
                    if not stop.is_set():
                        after = on_result(job, result)
                        follow_up = after if isinstance(after, Job) else None
        except BaseException as exc:  # surfaced to the caller below
            with lock:
                failures.append(exc)
            stop.set()
        finally:
            if worker is not None:
                worker.stop()

    threads = [threading.Thread(target=loop, args=(i,), daemon=True) for i in range(count)]
    for thread in threads:
        thread.start()
    try:
        while any(t.is_alive() for t in threads):
            for thread in threads:
                thread.join(timeout=0.2)
    except KeyboardInterrupt:
        stop.set()
        with lock:
            for worker in list(live):
                worker.stop(kill=True)
        raise
    if failures:
        raise failures[0]
    return engine
