#!/usr/bin/env bash
# Runs TPC-H on every engine, checked against DuckDB.
# Usage: ./demo.sh [scale factor], default 0.1
set -euo pipefail
cd "$(dirname "$0")"

SF="${1:-0.1}"
DATA="data/sf${SF}"
for tool in java mvn; do
  command -v "$tool" >/dev/null || { echo "demo.sh needs $tool on the PATH" >&2; exit 1; }
done

echo "==> compiling"
mvn -q -B test-compile
CP_FILE=$(mktemp)
trap 'rm -f "$CP_FILE"' EXIT
mvn -q -B dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$CP_FILE"
CP="target/test-classes:target/classes:$(cat "$CP_FILE")"

if [ ! -f "$DATA/part.tbl" ]; then
  echo "==> generating TPC-H scale factor $SF into $DATA"
  java -cp "$CP" columnar.tpch.TpchData "$SF" "$DATA"
fi

HEAP=(-Xms4g -Xmx4g)
if awk "BEGIN { exit !($SF >= 1) }"; then
  HEAP=(-Xms8g -Xmx8g)
fi

echo "==> six TPC-H queries, three engines, each checked against DuckDB"
java "${HEAP[@]}" -cp "$CP" columnar.tpch.TpchScaleCheck "$DATA"

echo "==> TPC-H Q6 timed on each engine: 8 warmups, 15 runs"
java "${HEAP[@]}" -XX:+AlwaysPreTouch -cp "$CP" columnar.bench.EngineBenchmark "$DATA" 8 15 Q6
