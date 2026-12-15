"""Where the analysis scripts find the raw results.

Default: ../data/raw (download the Zenodo record there, see ../data/README.md). Set
LATENCY_COST_DATA to use another folder. The folder holds stateful/500k/<run>/ and
stateless/{1M,2M}/<run>/, as in the Zenodo archives.
"""
import os

DATA = os.environ.get("LATENCY_COST_DATA",
                      os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "data", "raw"))
STATEFUL = os.path.join(DATA, "stateful")
STATELESS = os.path.join(DATA, "stateless")
