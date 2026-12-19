"""Local Git hooks. Never send matches to external validation APIs."""
import re
import shutil
import subprocess
import sys

PINNED = {
    b"vendor/muse-gadget-sdk/linux/tests/vectors/distrusted_roots.pem":
        b"69ad5ed6d29fdef18b0cbf53ce9264e579304b37",
    b"gradle/wrapper/gradle-wrapper.jar": b"5097068a8d375f5bf0d15693fb5b3615c972a801",
    b"vendor/muse-gadget-sdk/linux/tests/vectors/link_pairing_v5.json":
        b"69bd40db56f6e0830d91845988aca2f2b07404cd",
}
PRIVATE = re.compile(
    rb"(^|/)(\.work|out|build|\.gradle|\.idea|\.env(?:\..*)?|local\.properties|"
    rb"pairing\.json|sdk[-_]token|google-services\.json|.*\.(?:apk|aab|zip|jar|key|jks|"
    rb"keystore|p12|log|png|jpe?g|webp|mp4|heic|db|sqlite|pem))($|/)", re.I)



def git(*args):
    return subprocess.check_output(["git", *args])


def guard(raw):
    # Each record is mode, object id, type/stage, tab, path (NUL terminated).
    names = []
    for entry in raw.split(b"\0"):
        if not entry:
            continue
        info, path = entry.split(b"\t", 1)
        mode, kind, oid = info.split()
        if kind != b"blob":
            oid = kind  # git ls-files --stage
        if mode not in (b"100644", b"100755"):
            sys.exit("Blocked symlink or submodule.")
        if path in PINNED:
            if oid != PINNED[path]:
                sys.exit("Pinned upstream file changed. Review before updating its Git object ID.")
        elif PRIVATE.search(path):
            sys.exit("Blocked a private path or generated file. Check git status locally.")
        names.append(path)
    return b"\n".join(names)


def scan(*args, data=b""):
    exe = shutil.which("betterleaks")
    if not exe:
        sys.exit("Betterleaks is required. Install it and retry.")
    subprocess.run([exe, *args, "--config", ".betterleaks.toml", "--no-banner", "--redact",
                    "--ignore-gitleaks-allow"], input=data, check=True)


def check():
    if sys.argv[1] == "pre-commit":
        scan("stdin", data=guard(git("ls-files", "--stage", "-z")))
        scan("git", "--pre-commit", "--staged")
        return
    for line in sys.stdin.buffer:
        local, oid, remote, _ = line.split()
        if not oid.strip(b"0"):
            continue  # ref deletion
        if not re.fullmatch(b"[a-f0-9]{40}", oid):
            sys.exit("Unknown object ID")
        # Check every reachable commit, including initial pushes, rewritten branches and merges.
        tip = oid.decode()
        meta = [local, remote, git("log", "--format=%an <%ae>%n%cn <%ce>%n%B", tip)]
        while git("cat-file", "-t", tip).strip() == b"tag":
            tag = git("cat-file", "tag", tip)
            meta.append(tag)
            tip = tag.splitlines()[0].split()[1].decode()
        git("rev-parse", "--verify", tip + "^{commit}")
        for commit in git("rev-list", tip).splitlines():
            meta.append(guard(git("ls-tree", "-rz", commit.decode())))
        scan("stdin", data=b"\n".join(meta))
        scan("git", "--log-opts=-m --full-history " + tip)


if __name__ == "__main__":
    try:
        check()
    except subprocess.CalledProcessError:
        sys.exit("Scan failed or sensitive data found. Inspect locally before retrying.")
