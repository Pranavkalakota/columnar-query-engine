#!/usr/bin/env bash
# Opens a SQL prompt over TPC-H data.
# Usage: ./sql.sh [scale factor], default 0.1
set -euo pipefail
cd "$(dirname "$0")"

SF="${1:-0.1}"
DATA="data/sf${SF}"
for tool in java mvn; do
  command -v "$tool" >/dev/null || { echo "sql.sh needs $tool on the PATH" >&2; exit 1; }
done

if [ ! -f "$DATA/part.tbl" ]; then
  ./benchmarks/scripts/gen_tpch.sh "$SF"
fi
mvn -q -B compile
HEAP=-Xmx4g
if awk "BEGIN { exit !($SF >= 1) }"; then
  HEAP=-Xmx8g
fi
exec java "$HEAP" -cp target/classes columnar.cli.Repl "$DATA"
