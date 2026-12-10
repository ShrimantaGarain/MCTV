import importlib.util
import os
import sys
from pathlib import Path

try:
    import spaces  # type: ignore

    @spaces.GPU
    def _hf_zerogpu_keepalive():
        return None
except Exception:
    pass

SERVER_DIR = Path(__file__).parent / "server"
sys.path.insert(0, str(SERVER_DIR))

spec = importlib.util.spec_from_file_location("mctv_server_app", SERVER_DIR / "app.py")
assert spec and spec.loader
_server_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(_server_mod)

from aiohttp import web  # noqa: E402


def main() -> None:
    port = int(os.environ.get("PORT", 7860))
    app = _server_mod.create_app(port)
    print(f"Starting MCTV on 0.0.0.0:{port} (LAN IPs: {_server_mod.get_lan_ips()})")
    web.run_app(app, host="0.0.0.0", port=port, print=None)


if __name__ == "__main__":
    main()
