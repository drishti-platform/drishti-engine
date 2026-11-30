# Drishti Engine · engines by contract, proven with a JDK only.
#
# Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>.
# All rights reserved.
#
# PROPRIETARY AND CONFIDENTIAL.
#
# This file is the confidential and proprietary property of Ashutosh Sinha.
# Unauthorised copying, use, modification, distribution or disclosure of this
# file, via any medium, is strictly prohibited except with the express prior
# written permission of the copyright holder.
#
# See the LICENSE file in the root of this repository for the full terms.

"""The worker side of the supervisor's channel, wire version 1 (the twin of ``Frames.java`` and ``JavaWorker.java``).

Frames on standard input and output, big-endian: type (1 byte), call id (8), deadline in epoch milliseconds (8, 0: none), op length (2)
and op (UTF-8), body length (4) and body. Types: 1 READY, 2 CALL, 3 RESULT, 4 ERROR (op: the code; body: the words), 5 CANCEL,
6 PROGRESS (op: the words; body: the fraction as text), 7 SHUTDOWN, 8 STARTED (body: a fork child's pid as text). Standard error is the
worker's log. ``sys.stdout`` is moved to standard error: the channel is the only thing on standard output.

The worker ends itself (Windows has no job object, review D9): when standard input closes (the host is gone), and when a call runs
past its deadline by more than ``GRACE_SECONDS``. A reader thread does both, so a busy warm call cannot hold the worker alive.

Use::

    ch = Channel()
    ch.ready()
    for call in ch.calls(on_cancel=lambda call_id: ...):
        ch.running(call)
        try:
            ch.result(call.id, handle(call.op, call.body))
        except Exception as e:
            ch.error(call.id, "ENG-9000", "the worker's call failed (" + type(e).__name__ + ")")
        finally:
            ch.running(None)
"""
from __future__ import annotations

import os
import queue
import struct
import sys
import threading
import time

WIRE = 1
READY, CALL, RESULT, ERROR, CANCEL, PROGRESS, SHUTDOWN, STARTED = 1, 2, 3, 4, 5, 6, 7, 8
GRACE_SECONDS = 5.0
MAX_BODY = 1 << 30
EXIT_LATE = 75

_HEAD = struct.Struct(">BqqH")
_LEN = struct.Struct(">i")


class Frame:
    """One frame as read."""

    __slots__ = ("type", "id", "deadline", "op", "body")

    def __init__(self, type_: int, id_: int, deadline: int, op: str, body: bytes):
        self.type = type_
        self.id = id_
        self.deadline = deadline
        self.op = op
        self.body = body


def settings() -> dict:
    """What the supervisor told this worker: name, mode (fork or warm), isolation, memory and CPU limits, the wire version."""
    env = os.environ
    return {
        "name": env.get("DRISHTI_WORKER_NAME", "worker"),
        "mode": env.get("DRISHTI_WORKER_MODE", "warm"),
        "isolation": env.get("DRISHTI_WORKER_ISOLATION", "standard"),
        "memory": int(env.get("DRISHTI_WORKER_MEMORY", "0") or 0),
        "cpu_seconds": int(env.get("DRISHTI_WORKER_CPU_SECONDS", "0") or 0),
        "wire": int(env.get("DRISHTI_WORKER_WIRE", str(WIRE)) or WIRE),
    }


def _read_exact(stream, n: int) -> bytes | None:
    data = bytearray()
    while len(data) < n:
        chunk = stream.read(n - len(data))
        if not chunk:
            return None if not data else bytes(data)
        data.extend(chunk)
    return bytes(data)


class Channel:
    """The worker's end of the channel: send frames from any thread, receive calls on the main thread."""

    def __init__(self, stdin=None, stdout=None):
        self._in = stdin if stdin is not None else sys.stdin.buffer
        self._out = stdout if stdout is not None else sys.stdout.buffer
        sys.stdout = sys.stderr
        self._lock = threading.Lock()
        self._deadline_ms = 0
        self._calls: queue.Queue = queue.Queue()

    # ---- sending -----------------------------------------------------------------------------------------------------------------
    def send(self, type_: int, id_: int, op: str = "", body: bytes = b"", deadline: int = 0) -> None:
        o = op.encode("utf-8")
        b = body or b""
        if len(o) > 0xFFFF or len(b) > MAX_BODY:
            raise ValueError(f"a frame too large: op {len(o)} bytes, body {len(b)} bytes")
        with self._lock:
            try:
                self._out.write(_HEAD.pack(type_, id_, deadline, len(o)) + o + _LEN.pack(len(b)))
                self._out.write(b)
                self._out.flush()
            except (BrokenPipeError, OSError):
                os._exit(0)  # the host is gone

    def ready(self, **words) -> None:
        parts = [f"wire={WIRE}", f"pid={os.getpid()}", "runtime=python " + sys.version.split()[0]]
        parts += [f"{k}={v}" for k, v in words.items()]
        self.send(READY, 0, ";".join(parts))

    def result(self, id_: int, body: bytes) -> None:
        self.send(RESULT, id_, "", body)

    def error(self, id_: int, code: str, words: str) -> None:
        self.send(ERROR, id_, code, words.encode("utf-8"))

    def progress(self, id_: int, fraction: float, words: str = "") -> None:
        self.send(PROGRESS, id_, words, repr(float(fraction)).encode("ascii"))

    def started(self, id_: int, pid: int) -> None:
        self.send(STARTED, id_, "", str(pid).encode("ascii"))

    # ---- receiving ---------------------------------------------------------------------------------------------------------------
    def read(self) -> Frame | None:
        """One frame; None at the end of input between frames; EOFError for a frame cut short."""
        head = _read_exact(self._in, _HEAD.size)
        if head is None:
            return None
        if len(head) < _HEAD.size:
            raise EOFError("a frame cut short")
        type_, id_, deadline, ol = _HEAD.unpack(head)
        op = _read_exact(self._in, ol) if ol else b""
        size = _read_exact(self._in, _LEN.size)
        if op is None or len(op) != ol or size is None or len(size) != _LEN.size:
            raise EOFError("a frame cut short")
        (bl,) = _LEN.unpack(size)
        if bl < 0 or bl > MAX_BODY:
            raise EOFError(f"a broken frame (body {bl} bytes)")
        body = _read_exact(self._in, bl) if bl else b""
        if body is None or len(body) != bl:
            raise EOFError("a frame cut short")
        return Frame(type_, id_, deadline, op.decode("utf-8"), body)

    def calls(self, on_cancel=None):
        """Yields each CALL frame on the calling thread until SHUTDOWN. A reader thread takes CANCEL (``on_cancel(call_id)``) and ends the
        process when standard input closes; a watch thread ends it when a call runs past its deadline by more than the grace."""
        threading.Thread(target=self._reader, args=(on_cancel,), name="drishti-worker-reader", daemon=True).start()
        threading.Thread(target=self._watch, name="drishti-worker-deadline", daemon=True).start()
        while True:
            frame = self._calls.get()
            if frame is None:
                return
            yield frame

    def running(self, call: Frame | None) -> None:
        """Marks the call now running (its deadline watched), or none."""
        self._deadline_ms = call.deadline if call is not None else 0

    def _reader(self, on_cancel) -> None:
        try:
            while True:
                f = self.read()
                if f is None:
                    break
                if f.type == CALL:
                    self._calls.put(f)
                elif f.type == CANCEL:
                    if on_cancel is not None:
                        try:
                            on_cancel(f.id)
                        except Exception as e:  # noqa: BLE001 (a cancel that fails changes nothing; the supervisor kills after its grace)
                            sys.stderr.write(f"worker: a cancel failed: {type(e).__name__}\n")
                elif f.type == SHUTDOWN:
                    self._calls.put(None)
                    return
        except (EOFError, OSError, ValueError) as e:
            sys.stderr.write(f"worker: the channel broke ({e}); ending\n")
        sys.stderr.flush()
        os._exit(0)  # standard input closed: the host is gone; a running call is not waited for

    def _watch(self) -> None:
        while True:
            d = self._deadline_ms
            if d and time.time() * 1000 > d + GRACE_SECONDS * 1000:
                sys.stderr.write(f"worker: a call ran past its deadline by more than {GRACE_SECONDS:.0f} s; the worker ends itself\n")
                sys.stderr.flush()
                os._exit(EXIT_LATE)
            time.sleep(0.25)
