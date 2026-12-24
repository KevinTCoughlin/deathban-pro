#!/usr/bin/env bash
# Boot Paper with the built plugin and run the headless client test: the
# death-ban title, the kick, the login denial, the return, a MiniMessage value,
# the configuration errors, the new-player grace period, death-cause rules, and
# the plugin API through a test plugin. Then boot twice more with a bad config.yml.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PAPER_VERSION="${PAPER_VERSION:-26.3}"
PAPER_BUILD="${PAPER_BUILD:-278}"
USER_AGENT="${PAPER_USER_AGENT:-deathban-pro-e2e/2.1 (https://github.com/KevinTCoughlin/deathban-pro)}"
STARTUP_TIMEOUT="${PAPER_SMOKE_TIMEOUT:-180}"
# Not 25565 and 25575: a real server on this machine may own them. The test
# would then fail to bind, and the client would send its commands there.
PORT="${E2E_PORT:-25567}"
RCON_PORT="${RCON_PORT:-25587}"
RCON_PASSWORD="${RCON_PASSWORD:-deathban-e2e}"
# Long enough to reconnect while the ban is active, short enough to wait out.
BAN_SECONDS="${E2E_BAN_SECONDS:-12}"

java_major="$(java -version 2>&1 | awk -F'[".]' '/version/ { print $2; exit }')"
if [[ "${java_major}" -lt 25 ]]; then
  echo "The DeathBan Pro end-to-end test needs Java 25 or newer (found ${java_major})." >&2
  exit 1
fi
if ! command -v node >/dev/null 2>&1; then
  echo "node is required for the headless client." >&2
  exit 1
fi

plugin_jar="${1:-}"
if [[ -z "${plugin_jar}" ]]; then
  mapfile -t jars < <(find "${ROOT}/build/libs" -maxdepth 1 -type f -name 'DeathBanPro-*.jar' | sort)
  if [[ ${#jars[@]} -ne 1 ]]; then
    echo "Expected one DeathBanPro jar in build/libs, found ${#jars[@]}." >&2
    printf '  %s\n' "${jars[@]:-}" >&2
    exit 1
  fi
  plugin_jar="${jars[0]}"
fi
if [[ ! -f "${plugin_jar}" ]]; then
  echo "Plugin jar not found: ${plugin_jar}" >&2
  exit 1
fi
# A test-only plugin that uses the plugin API, built by ./gradlew build (apiProbeJar).
probe_jar="${E2E_API_PROBE_JAR:-${ROOT}/build/libs/e2e/DeathBanApiProbe.jar}"
if [[ ! -f "${probe_jar}" ]]; then
  echo "API probe plugin not found: ${probe_jar}. Run ./gradlew build or ./gradlew apiProbeJar." >&2
  exit 1
fi

for p in "${PORT}" "${RCON_PORT}"; do
  if (exec 3<>"/dev/tcp/127.0.0.1/${p}") 2>/dev/null; then
    echo "Port ${p} is already in use on this machine. Set E2E_PORT or RCON_PORT to a free port." >&2
    exit 1
  fi
done

work="${ROOT}/build/e2e-server"
cache="${ROOT}/build/e2e-cache"
rm -rf "${work}"
mkdir -p "${work}/plugins/DeathBanPro" "${cache}"
log="${work}/e2e.log"
: >"${log}"
failed=0
server_pid=""
server_in=""
paper_partial=""

stop_server() {
  if [[ -n "${server_pid}" ]] && kill -0 "${server_pid}" 2>/dev/null; then
    if [[ -n "${server_in}" ]]; then
      { echo stop >&"${server_in}"; } 2>/dev/null || true
    fi
    local _i
    for _i in $(seq 1 30); do
      kill -0 "${server_pid}" 2>/dev/null || break
      sleep 1
    done
    kill "${server_pid}" 2>/dev/null || true
    wait "${server_pid}" 2>/dev/null || true
  fi
  server_pid=""
  server_in=""
}

cleanup() {
  local status=$?
  stop_server
  if [[ -n "${paper_partial}" ]]; then
    rm -f "${paper_partial}"
  fi
  if [[ "${failed}" -ne 0 || "${status}" -ne 0 ]]; then
    echo "----- Paper e2e log (last 200 lines) -----" >&2
    tail -n 200 "${log}" >&2 || true
  fi
}
trap cleanup EXIT

# One death bans, and every ban is short.
write_config() {
  cat >"${work}/plugins/DeathBanPro/config.yml" <<CONFIG
debug: false
update-check: false
metrics: false
mode: $1
shared-lives:
  default-lives: 10
  max-lives: 20
  allow-teams: true
  empty-pool-ban: 1h
rolling-window:
  enabled: true
  duration: $2
  max-deaths: $3
ban-durations:
  1: ${BAN_SECONDS}s
  2: ${BAN_SECONDS}s
  3: ${BAN_SECONDS}s
offense-reset:
  enabled: false
  clean-period: 168h
enabled-worlds: []
disabled-worlds: []
bypass-permission: deathban.bypass
theme: default
theme-sounds: false
theme-particles: false
CONFIG
}

boot() {
  cd "${work}"
  coproc SERVER {
    java -Xms512M -Xmx1024M -Dcom.mojang.eula.agree=true -jar "${paper_jar}" --nogui >>"${log}" 2>&1
  }
  # shellcheck disable=SC2153 # coproc sets SERVER_PID
  server_pid="${SERVER_PID}"
  server_in="${SERVER[1]}"
}

# Wait for "Done (" in the log, counted from line $1.
wait_done() {
  local from="$1" deadline=$((SECONDS + STARTUP_TIMEOUT))
  while ((SECONDS < deadline)); do
    if ! kill -0 "${server_pid}" 2>/dev/null; then
      echo "Paper exited during startup." >&2
      return 1
    fi
    if grep -q "Done (" < <(tail -n "+${from}" "${log}"); then
      return 0
    fi
    sleep 2
  done
  echo "Timed out after ${STARTUP_TIMEOUT}s waiting for Paper to start." >&2
  return 1
}

write_config individual 24h 1
printf 'eula=true\n' >"${work}/eula.txt"
cat >"${work}/server.properties" <<EOF
online-mode=false
server-port=${PORT}
server-ip=127.0.0.1
enable-rcon=true
rcon.port=${RCON_PORT}
rcon.password=${RCON_PASSWORD}
broadcast-rcon-to-ops=false
motd=deathban-e2e
level-name=world
level-type=minecraft:flat
generate-structures=false
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
view-distance=4
simulation-distance=4
max-players=4
spawn-protection=0
difficulty=peaceful
gamemode=survival
force-gamemode=true
white-list=false
enforce-secure-profile=false
prevent-proxy-connections=false
sync-chunk-writes=false
EOF

paper_jar="${cache}/paper-${PAPER_VERSION}-${PAPER_BUILD}.jar"
meta="$(curl --proto '=https' --tlsv1.2 -fsSL -A "${USER_AGENT}" "https://fill.papermc.io/v3/projects/paper/versions/${PAPER_VERSION}/builds/${PAPER_BUILD}")"
paper_sha="$(printf '%s' "${meta}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["downloads"]["server:default"]["checksums"]["sha256"])')"
if ! echo "${paper_sha}  ${paper_jar}" | sha256sum -c --status 2>/dev/null; then
  paper_url="$(printf '%s' "${meta}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["downloads"]["server:default"]["url"])')"
  paper_partial="${paper_jar}.partial"
  curl --proto '=https' --tlsv1.2 -fsSL -A "${USER_AGENT}" -o "${paper_partial}" "${paper_url}"
  mv "${paper_partial}" "${paper_jar}"
  paper_partial=""
  echo "${paper_sha}  ${paper_jar}" | sha256sum -c --status
fi
cp "${plugin_jar}" "${work}/plugins/DeathBanPro.jar"
cp "${probe_jar}" "${work}/plugins/DeathBanApiProbe.jar"

boot
if ! wait_done 1; then
  failed=1
  exit 1
fi
if grep -q "Error occurred while enabling DeathBanPro" "${log}" ||
  grep -q "DeathBan Pro was not enabled" "${log}" ||
  ! grep -q "\[DeathBanPro\] Enabling DeathBanPro" "${log}"; then
  echo "DeathBan Pro did not enable." >&2
  failed=1
  exit 1
fi

cd "${ROOT}/scripts/e2e"
if [[ ! -d node_modules/@wp2508/mineflayer ]]; then
  npm ci
fi
if ! SERVER_DIR="${work}" \
  E2E_HOST=127.0.0.1 \
  E2E_PORT="${PORT}" \
  RCON_PORT="${RCON_PORT}" \
  RCON_PASSWORD="${RCON_PASSWORD}" \
  E2E_BAN_SECONDS="${BAN_SECONDS}" \
  node e2e.cjs; then
  failed=1
  exit 1
fi
stop_server

# Boot with the config.yml as written, and check that the plugin is not enabled
# and that the log says each of the remaining arguments.
expect_refused_at_startup() {
  local label="$1" want from startup
  shift
  from=$(($(wc -l <"${log}") + 1))
  boot
  if ! wait_done "${from}"; then
    failed=1
    exit 1
  fi
  startup="$(tail -n "+${from}" "${log}")"
  for want in "$@" "DeathBan Pro was not enabled"; do
    if ! grep -qF -- "${want}" <<<"${startup}"; then
      echo "FAIL startup with ${label}: the log does not say: ${want}" >&2
      failed=1
    fi
  done
  if [[ "${failed}" -ne 0 ]]; then
    exit 1
  fi
  echo "PASS startup with ${label} does not enable the plugin"
  stop_server
}

# A config.yml with three bad values must stop the plugin at startup, and the
# one error must name all three.
write_config teams later 0
expect_refused_at_startup "a config.yml with three bad values" \
  "Invalid config.yml: Invalid configuration:" \
  "mode must be 'individual' or 'shared'" \
  "rolling-window.duration" \
  "rolling-window.max-deaths"

# A config.yml that is not YAML must stop it too, and the log must say why.
# Bukkit loads such a file as empty over the shipped config.yml.
write_config individual 24h 1
printf 'broken: [\n' >>"${work}/plugins/DeathBanPro/config.yml"
expect_refused_at_startup "a config.yml that is not YAML" \
  "Invalid config.yml: config.yml is not valid YAML"

echo "DeathBan Pro end-to-end test passed on Paper ${PAPER_VERSION} build ${PAPER_BUILD}."
