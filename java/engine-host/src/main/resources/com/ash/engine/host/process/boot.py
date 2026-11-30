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

"""The boot script of every Python worker and job the supervisor starts: ``<python> -I -B boot.py <module> <args>``.

Isolated mode (``-I``) reads no ``PYTHON*`` variable and puts neither the script's folder nor the user's site folder on the path, so
this script makes the path: its own folder first (``guard``, the sandbox, and ``channel``, the wire, are the supervisor's and are never
shadowed), then the engine's code path from ``DRISHTI_WORKER_PATH``. Then it runs the module as ``__main__``. Python 3.10 or later
(the floor is the supervisor's one constant; 3.13 is the version tested on Windows). Nothing is installed, ever.
"""
from __future__ import annotations

import os
import runpy
import sys


def main() -> None:
    here = os.path.dirname(os.path.abspath(__file__))
    code = [p for p in os.environ.get("DRISHTI_WORKER_PATH", "").split(os.pathsep) if p]
    sys.path[:0] = [here] + code
    if len(sys.argv) < 2:
        sys.stderr.write("boot: no module named; the supervisor starts boot.py <module> <args>\n")
        raise SystemExit(2)
    module = sys.argv[1]
    sys.argv = [module] + sys.argv[2:]
    runpy.run_module(module, run_name="__main__", alter_sys=True)


if __name__ == "__main__":
    main()
