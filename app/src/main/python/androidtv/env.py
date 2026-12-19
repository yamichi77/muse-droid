# Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
"""Shared app setup: state paths and logging, configured once.

Both the service and pairing entry points go through here so the state
directory layout and log format can't drift between them.
"""

from __future__ import annotations

import logging
import os


def _set_proxy(proxy: str, no_proxy: str) -> None:
    """Point the SDK at the device's proxy, or forget one that was removed.

    The process outlives a service restart, so an empty value must clear what
    an earlier start set.
    """
    for names, value in ((("https_proxy", "http_proxy", "HTTPS_PROXY", "HTTP_PROXY"), proxy),
                         (("no_proxy", "NO_PROXY"), no_proxy)):
        for name in names:
            if value:
                os.environ[name] = value
            else:
                os.environ.pop(name, None)


def configure(files_dir: str, cache_dir: str | None = None,
              proxy: str = "", no_proxy: str = "") -> None:
    from androidtv import lifecycle
    lifecycle.tighten(files_dir)
    _set_proxy(proxy, no_proxy)
    state = os.path.join(files_dir, "musegadget")
    os.environ["MUSEGADGET_STATE_DIR"] = state
    # Unpairing empties a state directory the SDK made, and only drops the
    # pairing from one it didn't. Ours also holds the device's scenes.
    os.makedirs(state, mode=0o700, exist_ok=True)
    # Chaquopy loads its CA list by patching SSLContext, so OpenSSL's default
    # paths name nothing. The SDK checks those paths and won't connect without one.
    bundle = os.path.join(files_dir, "chaquopy", "cacert.pem")
    if os.path.isfile(bundle):
        os.environ["SSL_CERT_FILE"] = bundle
    if cache_dir is not None:
        os.environ["MUSEGADGET_SOCKET"] = os.path.join(cache_dir, "musegadget.sock")
    if not logging.getLogger().handlers:
        logging.basicConfig(
            level=logging.INFO,
            format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        )


