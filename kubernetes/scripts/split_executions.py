#!/usr/bin/env python3

import json
import re
import shutil
import sys
from pathlib import Path


if len(sys.argv) != 2:
    print(f"Usage: {Path(sys.argv[0]).name} FOLDER")
    sys.exit(1)

base = Path(sys.argv[1]).expanduser().resolve()

if not base.is_dir():
    print(f"Not a directory: {base}", file=sys.stderr)
    sys.exit(1)

# Any experiment id (was exp0..exp7 only, which left exp8+ unsplit when the
# operator's results were not cleared between queues). The per-file pattern below
# requires [-_] after the id, so exp1 never picks up exp10_* files.
for config_file in sorted(base.glob("exp*-execution-configuration")):
    match = re.fullmatch(r"exp(\d+)-execution-configuration", config_file.name)
    if not match:
        continue
    experiment_id = match.group(1)

    with config_file.open() as file:
        config = json.load(file)

    folder_name = config["name"]
    destination = base / folder_name
    destination.mkdir(exist_ok=True)

    pattern = re.compile(rf"^exp{experiment_id}([-_].*)$")

    for source in base.iterdir():
        if not source.is_file():
            continue

        match = pattern.match(source.name)
        if not match:
            continue

        new_name = f"exp0{match.group(1)}"
        target = destination / new_name

        if target.exists():
            raise FileExistsError(f"Target already exists: {target}")

        shutil.move(str(source), str(target))

    print(f"Moved experiment {experiment_id} into {destination.name}")