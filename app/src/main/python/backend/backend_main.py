"""M5C Hub backend entry — runs ankerctl's webserver inside Chaquopy on Android.

Called from Kotlin (BackendService) with the app's filesDir so platformdirs
writes config/databases under the app's private storage.
"""
from __future__ import annotations
import os
import sys
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parent
# On PC, backend/ must be on sys.path for `import cli`. Under Chaquopy the
# AssetFinder path is virtual (not on disk) and must NOT go into sys.path.
if "AssetFinder" not in str(BACKEND_DIR) and str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

_started = False


def start(files_dir: str, host: str = "0.0.0.0", port: int = 4470):
    """Bootstrap config and run the ankerctl webserver (blocking)."""
    global _started
    files_dir = str(files_dir)
    os.environ["HOME"] = files_dir
    os.environ["XDG_CONFIG_HOME"] = os.path.join(files_dir, ".config")
    os.environ["XDG_DATA_HOME"] = os.path.join(files_dir, ".local", "share")
    os.environ["XDG_CACHE_HOME"] = os.path.join(files_dir, ".cache")

    from cli.config import configmgr

    mgr = configmgr()
    cfg_path = mgr.config_path("default")
    if not cfg_path.exists():
        bundled = BACKEND_DIR / "default_config.json"
        if not bundled.exists():
            # also allow assets copied next to files dir by Kotlin
            bundled = Path(files_dir) / "default_config.json"
        if bundled.exists():
            cfg_path.parent.mkdir(parents=True, exist_ok=True)
            import shutil
            shutil.copy(str(bundled), str(cfg_path))
        else:
            raise RuntimeError("no printer config found (default_config.json missing)")

    with mgr.open() as cfg:
        if not cfg or not cfg.printers:
            raise RuntimeError("printer config empty — re-import needed")

    if "AssetFinder" not in str(BACKEND_DIR):
        os.chdir(str(BACKEND_DIR))
    from web import webserver
    webserver(mgr, 0, host, port, insecure=True)


def start_background(files_dir: str, host: str = "0.0.0.0", port: int = 4470):
    import threading
    t = threading.Thread(target=start, args=(files_dir, host, port), daemon=True)
    t.start()
    return t


if __name__ == "__main__":
    start(os.getcwd())
