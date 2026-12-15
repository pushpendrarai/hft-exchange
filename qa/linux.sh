#!/usr/bin/env bash
# Run in a dedicated test environment. Use JDK 21, Maven, Python 3 and Node 22+.
set -eu
cd "$(dirname "$0")/.."
dir=$(mktemp -d)
echo "QA data and logs: $dir"
mkdir "$dir/out"
if [ -z "${HFT_TEST_CP:-}" ]; then
  mvn -f engine/pom.xml -B -ntp org.apache.maven.plugins:maven-dependency-plugin:3.6.1:build-classpath -Dmdep.outputFile="$dir/cp"
  HFT_TEST_CP=$(cat "$dir/cp")
fi
cp="$dir/out:$HFT_TEST_CP"
java -m jdk.compiler/com.sun.tools.javac.Main -source 21 -target 21 -proc:none -cp "$cp" -d "$dir/out" engine/src/*.java engine/test/*.java
java @engine/jvm.args -cp "$cp" BookTest
pids=()
stop_cluster() {
  touch "$dir/stop"
  for pid in "${pids[@]}"; do wait "$pid" || true; done
  pids=()
}
trap stop_cluster EXIT
start_cluster() {
  rm -f "$dir/stop"
  for stage in risk sequencer matching oms Gateway Telemetry; do
    case "$stage" in
      Gateway) args=(Gateway "$dir" 8721);;
      Telemetry) args=(Telemetry "$dir" 8731);;
      *) args=(Worker "$stage" "$dir");;
    esac
    java @engine/jvm.args -cp "$cp" "${args[@]}" >>"$dir/$stage.log" 2>&1 &
    pids+=("$!")
  done
  node scripts/desk.mjs 8711 "$dir" >>"$dir/desk.log" 2>&1 &
  pids+=("$!")
  for n in {1..120}; do
    sleep .5
    for pid in "${pids[@]}"; do
      if ! kill -0 "$pid" 2>/dev/null; then tail -n20 "$dir"/*.log; return 1; fi
    done
    if curl -fs --max-time 1 --noproxy '*' http://127.0.0.1:8711/api/health | python3 -c 'import json,sys; h=json.load(sys.stdin);sys.exit(not (h["online"] and {s["pid"] for s in h["services"]} == set(map(int,sys.argv[1:]))))' "${pids[@]:0:6}" 2>/dev/null; then return 0; fi
  done
  tail -n20 "$dir"/*.log
  return 1
}
start_cluster
python3 qa/e2e.py exercise
kill -KILL "${pids[0]}"
wait "${pids[0]}" || true
python3 qa/e2e.py worker-down
stop_cluster
start_cluster
python3 qa/e2e.py recover
