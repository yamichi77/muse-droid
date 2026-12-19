# Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
"""Private app storage."""
import logging, os, stat
log = logging.getLogger(__name__)


def tighten(files_dir: str) -> None:
    """Make the app's data directory and the state directory owner-only, as earlier releases left them looser."""
    for path in (files_dir, os.path.join(files_dir, "musegadget")):
        try:
            if stat.S_IMODE(os.stat(path).st_mode) & 0o077:
                os.chmod(path, 0o700)
        except FileNotFoundError:
            pass
        except OSError as exc:
            log.warning("could not tighten a directory: %s", type(exc).__name__)
