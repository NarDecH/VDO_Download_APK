"""Browser-profile helpers for the desktop app (v1.9.33).

The desktop window keeps a real Edge (WebView2) profile under
%APPDATA%/VDOGrabber/webview so websites stay logged in between runs.
This module owns that folder: where it lives, and how the user wipes it.

A wipe cannot always run while the window is open - WebView2 keeps the
profile files locked - so a clear request drops a flag file and the next
start deletes the whole profile folder before the window opens.
"""

from __future__ import annotations

import os
import shutil
import time

PROFILE_DIRNAME = "webview"
CLEAR_FLAG = "webview-clear.flag"


def profile_dir(data_dir: str) -> str:
    return os.path.join(data_dir, PROFILE_DIRNAME)


def flag_path(data_dir: str) -> str:
    return os.path.join(data_dir, CLEAR_FLAG)


def pending(data_dir: str) -> bool:
    """True when a user asked for a wipe and it has not completed yet."""
    return os.path.exists(flag_path(data_dir))


def request_clear(data_dir: str) -> dict:
    """Queue a full profile wipe for the next start."""
    path = flag_path(data_dir)
    os.makedirs(data_dir, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(str(time.time()))
    return {"ok": True, "flag": path, "dir": profile_dir(data_dir)}


def _count_files(path: str) -> int:
    total = 0
    for _root, _dirs, files in os.walk(path):
        total += len(files)
    return total


def apply_pending(data_dir: str) -> dict:
    """Delete the profile folder when a wipe was requested.

    Never raises: a locked file must not stop the app from starting. When
    some files stay locked the flag is kept, so the next start tries again.
    """
    out = {"cleared": False, "removed": 0, "failed": 0, "dir": profile_dir(data_dir)}
    if not pending(data_dir):
        return out
    target = out["dir"]
    out["removed"] = _count_files(target) if os.path.isdir(target) else 0
    if os.path.isdir(target):
        shutil.rmtree(target, ignore_errors=True)
    if os.path.isdir(target):
        out["failed"] = _count_files(target)
    try:
        os.makedirs(target, exist_ok=True)
    except OSError:
        pass
    out["cleared"] = out["failed"] == 0
    if out["cleared"]:
        try:
            os.remove(flag_path(data_dir))
        except OSError:
            pass
    return out
