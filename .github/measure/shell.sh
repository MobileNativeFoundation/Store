#!/usr/bin/env bash
# Runs the step script $1, and prints memory and disk every 5 seconds. Only for a measurement.
sample() {
  awk -v t="$(date +%T)" '/^MemAvailable|^SwapFree/ { v[$1] = int($2 / 1024) } END { printf "MEM %s available=%d swapfree=%d", t, v["MemAvailable:"], v["SwapFree:"] }' /proc/meminfo
  printf ' disk=%s' "$(df -BM --output=avail / | tail -1 | tr -d ' ')"
  ps -eo rss=,args= --sort=-rss | head -6 | awk '{
    name = "other:" $2
    if (/GradleDaemon/) name = "gradle"; else if (/KotlinCompileDaemon/) name = "kotlin"; else if (/GradleWorkerMain/) name = "worker"
    if ($1 > 150000) printf " %s=%d", name, $1 / 1024 }'
  echo
}
stop_before='(:mutations:build|:paging-androidx:build|:store5-interop:build)'
if [[ "${VARIANT}" == stop ]] && grep -qE "${stop_before}" "$1"; then ./gradlew --stop; fi
(while sleep 5; do echo "$(sample)"; done) &
sampler=$!
bash --noprofile --norc -eo pipefail "$1"
status=$?
kill "${sampler}"
echo "END $(sample)"
for pid in $(pgrep -f 'GradleDaemon|KotlinCompileDaemon'); do
  echo "HEAP $(ps -o args= -p "${pid}" | grep -oE 'GradleDaemon|KotlinCompileDaemon' | head -1) $(ps -o args= -p "${pid}" | grep -oE -- '-Xm[xs][^ ]+|-XX:Max[^ ]+' | tr '\n' ' ')"
  jcmd "${pid}" GC.heap_info 2>/dev/null | tail -n +2 | cut -c1-150
done
exit "${status}"
