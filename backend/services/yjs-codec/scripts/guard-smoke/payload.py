#!/usr/bin/env python3
"""Tiny sleeping process tree only; no application services or network access."""
import json
import os
import pathlib
import subprocess
import sys

seconds = 2 if sys.argv[2] == "success" else 60
# Emulate a PostgreSQL descendant changing session. The owner must still find it.
child = subprocess.Popen([sys.executable, "-c", f"import time; time.sleep({seconds})"],
                         start_new_session=True)
pathlib.Path(sys.argv[1]).write_text(json.dumps({"leader": os.getpid(), "child": child.pid}))
sys.exit(child.wait())
