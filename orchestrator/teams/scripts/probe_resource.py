"""Probe a configured prerequisite and a regular installation marker, read only."""
import os
from pathlib import Path
import stat
import sys


def check(prerequisite, marker):
    root = Path.cwd().resolve()
    for value in (prerequisite, marker):
        path = root / value
        if (Path(value).is_absolute() or '..' in path.parts or path.resolve() != path
                or not path.is_relative_to(root)):
            return 18
    if not stat.S_ISREG(os.stat(prerequisite).st_mode):
        return 18
    try:
        info = os.stat(marker)
    except FileNotFoundError:
        directory = Path(marker).parent
        # An incomplete installation needs diagnosis before allowing a clean install.
        try:
            if any(directory.iterdir()):
                return 18
        except FileNotFoundError:
            pass
        return 17
    return 0 if stat.S_ISREG(info.st_mode) and info.st_size > 0 else 18


if __name__ == "__main__":
    try:
        sys.exit(check(*sys.argv[1:]))
    except OSError:
        sys.exit(18)
