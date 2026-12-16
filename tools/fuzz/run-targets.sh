#!/usr/bin/env bash
# Runs inside the image built from tools/fuzz/Dockerfile. Compiles the library and the harnesses in fuzz/src, then runs
# Jazzer on each target. Use tools/fuzz.sh to start it.
#
#   /repo  the project, read-only
#   /out   build/fuzz: crashes/<target>/, corpus/<target>/ and logs/<target>.log
set -uo pipefail

SECONDS_PER_TARGET="$1"
JOBS="$2"
TARGETS="$3"

PACKAGE="org.lattejava.http.fuzz"
WORK="$(mktemp -d)"
cd "${WORK}"

# The library is compiled as its module and then put on the class path, where its internal packages are open to the
# harnesses. The harnesses are compiled here and nowhere else, so Jazzer never becomes a dependency of the project.
javac -nowarn -XDsuppressNotes -d "${WORK}/classes" $(find /repo/src/main/java -name '*.java') || exit 2
javac -nowarn -cp "${WORK}/classes:/opt/jazzer/jazzer_standalone.jar" -d "${WORK}/harnesses" $(find /repo/fuzz/src -name '*.java') || exit 2

if [[ -z "${TARGETS}" ]]; then
  TARGETS="$(cd /repo/fuzz/src/org/lattejava/http/fuzz && ls *Fuzzer.java | sed 's/\.java$//' | tr '\n' ' ')"
else
  TARGETS="${TARGETS//,/ }"
fi

for target in ${TARGETS}; do
  if [[ ! -f "${WORK}/harnesses/${PACKAGE//.//}/${target}.class" ]]; then
    echo "Unknown fuzz target [${target}]. The targets are the *Fuzzer classes in fuzz/src." >&2
    exit 2
  fi
done

run_target() {
  local target="$1"
  local crashes="/out/crashes/${target}"
  local log="/out/logs/${target}.log"
  rm -rf "${crashes}"
  mkdir -p "${crashes}" "/out/corpus/${target}" /out/logs "${WORK}/${target}"
  cd "${WORK}/${target}"

  # The first directory receives the inputs that reach new code. The seeds and the regression inputs are only read.
  local corpora=("/out/corpus/${target}")
  for directory in "/repo/fuzz/corpus/${target}" "/repo/fuzz/regressions/${target}"; do
    if [[ -d "${directory}" ]]; then
      corpora+=("${directory}")
    fi
  done

  # --keep_going lets a target use its whole time after a finding, and reports each distinct stack once.
  /opt/jazzer/jazzer \
      --cp="${WORK}/classes:${WORK}/harnesses" \
      --target_class="${PACKAGE}.${target}" \
      --instrumentation_includes="org.lattejava.**" \
      --keep_going=100 \
      --reproducer_path="${crashes}" \
      --jvm_args="-Xmx512m:-Xss1m" \
      -artifact_prefix="${crashes}/" \
      -max_len=4096 \
      -max_total_time="${SECONDS_PER_TARGET}" \
      -print_final_stats=1 \
      -rss_limit_mb=2048 \
      -timeout=10 \
      "${corpora[@]}" > "${log}" 2>&1
  echo "$?" > "${WORK}/${target}/exit"
  # Only the inputs are kept. The stack of each finding is in the log.
  rm -f "${crashes}"/Crash_*.java
}

export -f run_target
export PACKAGE SECONDS_PER_TARGET WORK
echo "Fuzzing [$(echo ${TARGETS} | wc -w | tr -d ' ')] targets for [${SECONDS_PER_TARGET}] seconds each, [${JOBS}] at a time"
echo ${TARGETS} | tr ' ' '\n' | xargs -P "${JOBS}" -I {} bash -c 'run_target {}'

failed=0
printf '\n%-28s %12s %9s  %s\n' "Target" "Executions" "Findings" "Result"
for target in ${TARGETS}; do
  executions="$(grep -a 'stat::number_of_executed_units' "/out/logs/${target}.log" | tail -1 | awk '{print $2}')"
  findings="$(find "/out/crashes/${target}" -type f | wc -l | tr -d ' ')"
  status="$(cat "${WORK}/${target}/exit" 2>/dev/null || echo "?")"
  result="ok"
  if [[ "${findings}" != "0" ]]; then
    result="FINDINGS in build/fuzz/crashes/${target}, stacks in build/fuzz/logs/${target}.log"
    failed=1
  elif [[ "${status}" != "0" ]]; then
    result="FAILED with exit status ${status}, see build/fuzz/logs/${target}.log"
    failed=1
  fi
  printf '%-28s %12s %9s  %s\n' "${target}" "${executions:-?}" "${findings}" "${result}"
done

exit "${failed}"
