#!/usr/bin/env python3
"""Register this driver in a Metabase checkout and drop it from tests that cannot apply. Run from the checkout root.

Metabase has no hook for out-of-tree drivers, so its deps files have to learn
about ours. Anchored on the vertica entries rather than line numbers, because
a diff against Metabase master goes stale within weeks.

Idempotent: already-patched files are left alone. Missing anchor is an error,
not a silent skip -- a driver that is not registered produces confusing
"could not locate namespace" failures much later.
"""

import sys
from pathlib import Path

EDITS = [
    # Make the driver's source visible as metabase/duckdb.
    (
        "modules/drivers/deps.edn",
        '  metabase/vertica            {:local/root "vertica"}}}',
        '  metabase/vertica            {:local/root "vertica"}\n'
        '  metabase/duckdb             {:local/root "duckdb"}\n'
        "  }}",
    ),
    # Put the driver's tests on the :drivers-dev test paths (first occurrence).
    (
        "deps.edn",
        '    "modules/drivers/vertica/test"]}',
        '    "modules/drivers/vertica/test"\n'
        '    "modules/drivers/duckdb/test"\n'
        "    ]}",
    ),
    # Let clj-kondo resolve :duckdb as a known driver keyword.
    (
        ".clj-kondo/config.edn",
        "              :vertica}}",
        "              :vertica\n              :duckdb}}",
    ),
    # This test saves a made-up connection option and expects to reconnect. DuckDB rejects unknown options, and
    # refuses a real one changed on a file that is already open, so the test cannot apply to this driver.
    (
        "test/metabase/driver/sql_jdbc/connection_drivers_test.clj",
        "(deftest connection-pool-invalidated-on-details-change\n"
        "  (mt/test-drivers (mt/driver-select {:+parent :sql-jdbc})",
        "(deftest connection-pool-invalidated-on-details-change\n"
        "  (mt/test-drivers (disj (mt/driver-select {:+parent :sql-jdbc}) :duckdb :duckdb-motherduck)",
    ),
    # Metabase picks the SQL parser's dialect from the driver name, which the test-only MotherDuck driver's is not.
    (
        "src/metabase/sql_tools/sqlglot/core.clj",
        '    :motherduck          "duckdb"\n',
        '    :motherduck          "duckdb"\n    :duckdb-motherduck   "duckdb"\n',
    ),
]


def main() -> int:
    for name, old, new in EDITS:
        path = Path(name)
        if not path.exists():
            print(f"{name}: missing -- are you in the Metabase checkout root?", file=sys.stderr)
            return 1
        text = path.read_text()
        if new in text:
            continue
        if old not in text:
            print(
                f"{name}: anchor not found, Metabase has moved this file.\n"
                f"  looked for: {old!r}",
                file=sys.stderr,
            )
            return 1
        path.write_text(text.replace(old, new, 1))
        print(f"{name}: patched for the duckdb driver")
    return 0


if __name__ == "__main__":
    sys.exit(main())
