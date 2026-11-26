#!/usr/bin/env python3
"""Turn bench/data/vendor_dependencies.csv into SQL that adds the shared (DECLARED) vendor dependencies.

Benchmark only. Pairs that already exist (every parent -> subcontractor link, created by migration V10 as a CONTRACT
edge) are left as they are. Usage from the repo root (PowerShell):

    python bench\\load_dependencies.py | docker exec -i fortivance-bench-mysql sh -c 'mysql -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE'

An optional argument names another data folder, for example bench\\data\\clustered.
"""
import csv
import sys
from pathlib import Path

DATA = Path(__file__).resolve().parent / 'data' / 'vendor_dependencies.csv'


def quote(s):
    return "'" + s.replace('\\', '\\\\').replace("'", "''") + "'"


def main():
    data = Path(sys.argv[1]) / 'vendor_dependencies.csv' if len(sys.argv) > 1 else DATA
    with data.open(encoding='utf-8', newline='') as f:
        pairs = [(r['vendor'], r['depends_on_vendor']) for r in csv.DictReader(f)]
    out = sys.stdout
    out.write('CREATE TEMPORARY TABLE bench_dep (vendor VARCHAR(200) NOT NULL, depends_on VARCHAR(200) NOT NULL);\n')
    for i in range(0, len(pairs), 500):
        rows = ','.join(f'({quote(a)},{quote(b)})' for a, b in pairs[i:i + 500])
        out.write(f'INSERT INTO bench_dep VALUES {rows};\n')
    out.write(
        "INSERT IGNORE INTO vendor_dependencies (vendor_id, depends_on_vendor_id, source)\n"
        "SELECT a.id, b.id, 'DECLARED' FROM bench_dep d\n"
        "JOIN vendors a ON a.name = d.vendor JOIN vendors b ON b.name = d.depends_on;\n")
    out.write("SELECT COUNT(*) AS file_rows FROM bench_dep;\n")
    out.write("SELECT source, COUNT(*) AS edges FROM vendor_dependencies GROUP BY source;\n")


if __name__ == '__main__':
    main()
