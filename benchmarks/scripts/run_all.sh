#!/usr/bin/env bash
#
# Regenerates every benchmark number in the README and docs/BENCHMARKS.md.
#
#   ./benchmarks/scripts/run_all.sh           # the full run, about 30 minutes
#   ./benchmarks/scripts/run_all.sh --quick   # SF0.1, to test the script
#
# Raw output goes to benchmarks/results/, which is gitignored.
# Charts and flame graphs go to docs/img/.
# Run it plugged in, with other apps closed.

set -euo pipefail
cd "$(dirname "$0")/../.."

SF=1; WARM=5; RUNS=9; PROFILE_SECONDS=30; OUT=benchmarks/results; IMG=docs/img
if [ "${1:-}" = "--quick" ]; then
  SF=0.1; WARM=1; RUNS=2; PROFILE_SECONDS=3; OUT=benchmarks/results-quick; IMG=$OUT/img
fi
DATA="data/sf$SF"
FLAGS=(-XX:+AlwaysPreTouch -XX:+UseParallelGC --add-modules jdk.incubator.vector)
mkdir -p "$OUT" "$IMG"

for sf in 0.1 "$SF"; do
  [ -f "data/sf$sf/lineitem.parquet" ] || ./benchmarks/scripts/gen_tpch.sh "$sf"
done

echo "==> compiling"
mvn -q -B test-compile
CP_FILE=$(mktemp)
trap 'rm -f "$CP_FILE"' EXIT
mvn -q -B dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$CP_FILE"
CP="target/test-classes:target/classes:$(cat "$CP_FILE")"

{
  echo "date:   $(date '+%Y-%m-%d %H:%M %Z')"
  echo "commit: $(git rev-parse --short HEAD)$(git diff --quiet || echo ', with uncommitted changes')"
  echo "cpu:    $(sysctl -n machdep.cpu.brand_string 2>/dev/null || lscpu | grep 'Model name' | cut -d: -f2)"
  echo "cores:  $(sysctl -n hw.perflevel0.physicalcpu 2>/dev/null) performance, $(sysctl -n hw.perflevel1.physicalcpu 2>/dev/null) efficiency"
  echo "memory: $(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1073741824 )) GB"
  echo "os:     $(sw_vers -productName 2>/dev/null) $(sw_vers -productVersion 2>/dev/null)"
  echo "jdk:    $(java -version 2>&1 | sed -n 2p)"
  echo "power:  $(pmset -g batt 2>/dev/null | head -1 | sed "s/Now drawing from //")"
  echo "flags:  ${FLAGS[*]}, heap per run below"
  echo "runs:   $WARM warmups, $RUNS measured, median reported; hot cache"
} | tee "$OUT/environment.txt"

# run <name> <heap GB> <class> <args...>
run() {
  local name=$1 heap=$2 class=$3; shift 3
  echo "==> $name, $(date +%H:%M:%S)"
  echo "heap: ${heap}g" > "$OUT/$name.txt"
  java "-Xms${heap}g" "-Xmx${heap}g" "${FLAGS[@]}" -cp "$CP" "columnar.bench.$class" "$@" | tee -a "$OUT/$name.txt"
}

run e4-encodings 8 EncodingBenchmark "$DATA" 3 5
run lz4 8 Lz4Benchmark "$DATA" 3 5
run e1-engines 12 EngineBenchmark "$DATA" "$WARM" "$RUNS"
run e2-batch-size 8 BatchSizeBenchmark data/sf0.1 3 5
run e3-projection 8 ProjectionBenchmark "$DATA" "$WARM" "$RUNS"
run e5-zone-maps 8 ZoneMapBenchmark "$DATA" "$WARM" "$RUNS"
run e6-scaling-memory 12 ScalingBenchmark "$DATA" memory "$WARM" "$RUNS"
run e6-scaling-parquet 8 ScalingBenchmark "$DATA" parquet "$WARM" "$RUNS"
run e8-parquet 8 ParquetBenchmark "$DATA/lineitem.parquet" "$WARM" "$RUNS"
run optimizer 12 OptimizerBenchmark "$DATA" "$WARM" "$RUNS"
run left-join 12 LeftJoinBenchmark "$DATA" "$WARM" "$RUNS"
run late 12 LateBenchmark "$DATA" "$WARM" "$RUNS"
run decimal 12 DecimalBenchmark "$DATA" "$WARM" "$RUNS"
run simd 12 SimdBenchmark "$DATA" "$WARM" "$RUNS"
FLAGS+=(-Dcolumnar.scalar=true)
run simd-off 12 SimdBenchmark "$DATA" "$WARM" "$RUNS"
FLAGS=(-XX:+AlwaysPreTouch -XX:+UseParallelGC --add-modules jdk.incubator.vector)

# Peak heap: no thread-local buffers and a small young generation.
FLAGS=(-Xmn64m -XX:-UseTLAB -XX:+UseParallelGC --add-modules jdk.incubator.vector)
run e6-heap-memory 12 ScalingBenchmark "$DATA" memory 1 1
run e6-heap-parquet 8 ScalingBenchmark "$DATA" parquet 1 1
FLAGS=(-XX:+AlwaysPreTouch -XX:+UseParallelGC --add-modules jdk.incubator.vector)

for engine in ROW_TUNED VECTOR; do
  name="e9-q1-$(echo $engine | tr 'A-Z_' 'a-z-')"
  run "$name" 12 ProfileTarget "$DATA" "$engine" Q1 "$PROFILE_SECONDS" "$OUT/$name.jfr"
  python3 benchmarks/scripts/flame.py "$OUT/$name.jfr" "$IMG/$name.svg" "TPC-H Q1 on $engine, SF$SF, one thread" \
    | tee -a "$OUT/$name.txt"
done

python3 benchmarks/scripts/plot.py "$OUT" "$IMG" "$SF"
echo "==> done: numbers in $OUT, images in $IMG"
