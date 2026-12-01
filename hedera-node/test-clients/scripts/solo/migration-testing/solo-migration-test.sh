#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Steps 1-3 of issue hiero-ledger/hiero-consensus-node#25552 (Migration Testing
# Regression Panel) as a stand-alone driver. Trimmed from the e2e-solo-cutover
# branch's solo-075-to-076-tss.sh — TSS/WRAPS-specific plumbing removed.
#
#   Step 1 — Version detection
#     Read version.txt, derive MAJOR.MINOR, compute the previous minor series,
#     pick the latest v<MAJOR>.<MINOR-1>.* tag by semantic-version precedence
#     whose build is published as the baseline (source) version. The upgrade
#     target is always the local build; its version is read from
#     HederaNode.jar's manifest.
#
#   Step 2 — Solo 3-node + Mirror Node deployment at the previous-minor tag
#     kind cluster + solo {init, cluster-ref, deployment, cluster-ref-setup,
#     keys, consensus network deploy, consensus node setup, consensus node
#     start, mirror node add --pinger} — all against the released CN image at
#     the tag computed in step 1. A blocks-only baseline (0.80+) also gets
#     `block node add`, and its mirror node reads blocks from that block node.
#
#   Step 3 — Upgrade to the local build (current branch)
#     `solo consensus network upgrade --local-build-path` (intentionally no
#     --upgrade-version; see upgrade_to_local), wait for pods + haproxy, then
#     verify each consensus node is actually running the local build's
#     HederaNode.jar via META-INF/MANIFEST.MF.
#
#   Block Node (ENABLE_BLOCK_NODE, default true)
#     A BN is deployed next to the baseline, the baseline CNs stream blocks to it, the
#     mirror importer reads from it once records stop, and after the upgrade every CN must
#     still be streaming to it (the CryptoCreate then has to reach the mirror through it).
#
# Steps 4+ (CryptoCreate smoke, runner label, Slack reporting, XTS plumbing)
# are out of scope here — they belong in the wrapping `zxc-*.yaml` workflow,
# not in this script.

set -euo pipefail
set +m

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../../../../../" && pwd)"

# Prefer an explicit SOLO_BIN_DIR; otherwise look in the usual non-sudo npm
# global prefix (`npm install -g --prefix ~/.npm-global`) before falling back
# to whatever's on PATH. macOS users routinely hit this when /usr/local is
# root-owned and they install solo into a user-writable prefix.
for d in \
    "${SOLO_BIN_DIR:-}" \
    "${HOME}/.npm-global/bin" \
    "$(npm config get prefix 2>/dev/null)/bin" ; do
  [[ -n "${d}" && -x "${d}/solo" ]] && PATH="${d}:${PATH}" && break
done
export PATH

SOLO_CLUSTER_NAME="${SOLO_CLUSTER_NAME:-solo-migration}"
SOLO_DEPLOYMENT="${SOLO_DEPLOYMENT:-solo-migration}"
SOLO_NAMESPACE="${SOLO_NAMESPACE:-solo}"
SOLO_CLUSTER_SETUP_NAMESPACE="${SOLO_CLUSTER_SETUP_NAMESPACE:-solo-setup}"
NODE_ALIASES="${NODE_ALIASES:-node1,node2,node3}"
KEEP_NETWORK="${KEEP_NETWORK:-true}"

LOCAL_BUILD_PATH="${LOCAL_BUILD_PATH:-${REPO_ROOT}/hedera-node/data}"
SOLO_UPGRADE_TIMEOUT_SECS="${SOLO_UPGRADE_TIMEOUT_SECS:-1800}"
# Solo's default mirror node can be too old for the baseline, so use the CITR pins. A
# blocks-only baseline uses the block node pin and the mirror node pin that reads blocks.
CITR_ENV_FILE="${REPO_ROOT}/.github/workflows/support/citr/.citr-env"
MIRROR_NODE_VERSION="${MIRROR_NODE_VERSION:-$({ sed -n 's/^citr-mirror-node-version=//p' "${CITR_ENV_FILE}" 2>/dev/null | head -n 1; } || true)}"
BLOCKS_MIRROR_NODE_VERSION="${BLOCKS_MIRROR_NODE_VERSION:-$({ sed -n 's/^bn-mirror-node-version=//p' "${CITR_ENV_FILE}" 2>/dev/null | head -n 1; } || true)}"
BLOCK_NODE_VERSION="${BLOCK_NODE_VERSION:-$({ sed -n 's/^block-node-version=//p' "${CITR_ENV_FILE}" 2>/dev/null | head -n 1; } || true)}"

# Block Node. The baseline CN streams blocks to a BN deployed next to it, and the upgraded
# build must keep streaming to it: once the new build stops writing record files, the mirror
# importer's only source is the BN. Without one, the importer errors forever on the first
# post-upgrade block ("No block node can provide block N"). Set ENABLE_BLOCK_NODE=false to skip.
ENABLE_BLOCK_NODE="${ENABLE_BLOCK_NODE:-true}"
BLOCK_NODE_ID="${BLOCK_NODE_ID:-1}"
BLOCK_NODE_VERSION="${BLOCK_NODE_VERSION:-$({ sed -n 's/^block-node-version=//p' "${CITR_ENV_FILE}" 2>/dev/null | head -n 1; } || true)}"
BLOCK_NODE_GRPC_PORT="${BLOCK_NODE_GRPC_PORT:-40840}"
BLOCK_NODE_READY_TIMEOUT_SECS="${BLOCK_NODE_READY_TIMEOUT_SECS:-600}"
BLOCK_NODE_STREAMING_TIMEOUT_SECS="${BLOCK_NODE_STREAMING_TIMEOUT_SECS:-300}"
BLOCK_NODE_INIT_IMAGE="${BLOCK_NODE_INIT_IMAGE:-docker.io/library/busybox:1.36.1}"
# The BN snaps its earliest managed block down to the first block the CNs publish; this only has
# to sit above the CN's current block when the BN is deployed.
BLOCK_NODE_EARLIEST_MANAGED_BLOCK="${BLOCK_NODE_EARLIEST_MANAGED_BLOCK:-1000}"
# HAPI version at which the mirror importer switches from record files to the BN (same pin as
# the three-stage cutover scenario).
MIRROR_BLOCK_CUTOVER_HAPIVERSION="${MIRROR_BLOCK_CUTOVER_HAPIVERSION:-0.79.0}"
HAPI_PATH="/opt/hgcapp/services-hedera/HapiApp2.0"
CN_BLOCK_NODE_COMMS_LOG="${HAPI_PATH}/output/block-node-comms.log"
CUTOVER_SCRIPT_DIR="${SCRIPT_DIR}/../e2e-block-stream-cutover"

# Step 4 (CryptoCreate smoke) port-forwards + operator credentials.
# Account 0.0.2 + the well-known genesis Ed25519 dev key is what Solo's local
# deployments seed by default. Override via env vars in CI if needed.
CN_GRPC_LOCAL_PORT="${CN_GRPC_LOCAL_PORT:-50211}"
MIRROR_REST_LOCAL_PORT="${MIRROR_REST_LOCAL_PORT:-5551}"
OPERATOR_ACCOUNT_ID="${OPERATOR_ACCOUNT_ID:-0.0.2}"
OPERATOR_PRIVATE_KEY="${OPERATOR_PRIVATE_KEY:-302e020100300506032b65700422042091132178e72057a1d7528025956fe39b0b847f200ab59b2fdd367017f3087137}"
SMOKE_POLL_TIMEOUT_MS="${SMOKE_POLL_TIMEOUT_MS:-60000}"

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/solo-migration.XXXXXX")"
CLUSTER_CREATED_THIS_RUN="false"

# Filled in by step 1.
DEPLOY_RELEASE_TAG=""
TARGET_VERSION=""

# Baseline source selection (step 1). BASELINE_MODE is "release-tag" (deploy a
# published v<prev>.* release, downloaded by solo) or "local-build" (no such tag
# yet — build the previous minor's release/<prev> branch from source and deploy
# it via --local-build-path). BASELINE_BUILD_PATH/BASELINE_WORKTREE are only set
# in local-build mode. DEPLOY_VERSION_LABEL is the semver label handed to
# `network deploy --release-tag` (a label only; not an artifact download);
# BASELINE_DESC is a human-readable label for logs.
BASELINE_MODE="release-tag"
BASELINE_BUILD_PATH=""
BASELINE_WORKTREE=""
DEPLOY_VERSION_LABEL=""
BASELINE_DESC=""

# TSS state written by a TSS library older than this cannot be upgraded without a
# coordinated hinTS/history reset (see hedera-node/docs/exact-weight-tss.md), so
# such a baseline is deployed with TSS off, as those releases ran in production.
MIN_MIGRATABLE_TSS_LIBRARY_VERSION="3.23.0"
# Set by step 1 when the baseline needs node property overrides.
BASELINE_APP_PROPS=""
# Set by configure_block_stream_props / the upgrade when ENABLE_BLOCK_NODE=true.
UPGRADE_APP_PROPS=""
UPGRADE_STARTED_UTC=""
RSA_BOOTSTRAP_ROSTER_FILE=""
BLOCK_NODE_VALUES_FILE=""
MIRROR_VALUES_FILE=""
# Set by step 1 when the baseline streams blocks only, so it needs a block node.
BASELINE_STREAMS_BLOCKS="false"

log() {
  printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || {
    echo "Required command not found: $1" >&2
    exit 1
  }
}

cleanup() {
  local ec=$?
  if [[ "${KEEP_NETWORK}" != "true" && "${CLUSTER_CREATED_THIS_RUN}" == "true" ]]; then
    kind delete cluster -n "${SOLO_CLUSTER_NAME}" >/dev/null 2>&1 || true
  fi
  # Remove the previous-minor baseline worktree (local-build fallback) if we
  # created one, so the primary checkout isn't left with a dangling worktree.
  if [[ -n "${BASELINE_WORKTREE}" ]]; then
    git -C "${REPO_ROOT}" worktree remove --force "${BASELINE_WORKTREE}" >/dev/null 2>&1 || true
    rm -rf "${BASELINE_WORKTREE}" >/dev/null 2>&1 || true
  fi
  rm -rf "${WORK_DIR}" >/dev/null 2>&1 || true
  exit "${ec}"
}
trap cleanup EXIT

validate_local_build_path() {
  local base="$1"
  [[ -f "${base}/apps/HederaNode.jar" ]] || return 1
  [[ -d "${base}/lib" ]] || return 1
}

wait_for_consensus_pods_ready() {
  local timeout_secs="${1:-600}"
  local node nodes=()

  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    log "Waiting for network-${node}-0 to become Ready"
    kubectl -n "${SOLO_NAMESPACE}" wait --for=condition=ready "pod/network-${node}-0" --timeout="${timeout_secs}s"
  done
}

wait_for_haproxy_ready() {
  local timeout_secs="${1:-600}"
  local node nodes=()

  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    log "Waiting for haproxy-${node} rollout to become ready"
    kubectl -n "${SOLO_NAMESPACE}" rollout status "deployment/haproxy-${node}" --timeout="${timeout_secs}s"
  done
}

# Read the Implementation-Version from a built data dir's HederaNode.jar manifest.
build_implementation_version() {
  local build_path="${1}"
  unzip -p "${build_path}/apps/HederaNode.jar" META-INF/MANIFEST.MF 2>/dev/null \
    | sed -n 's/^Implementation-Version: //p' | tr -d '\r' | head -n 1
}

local_build_implementation_version() {
  build_implementation_version "${LOCAL_BUILD_PATH}"
}

consensus_pod_implementation_version() {
  local pod="$1"
  kubectl -n "${SOLO_NAMESPACE}" exec "${pod}" -c root-container -- sh -lc \
    "unzip -p /opt/hgcapp/services-hedera/HapiApp2.0/data/apps/HederaNode.jar META-INF/MANIFEST.MF 2>/dev/null \
      | sed -n 's/^Implementation-Version: //p' | tr -d '\r' | head -n 1"
}

verify_local_build_on_consensus_nodes() {
  local node pod nodes=() local_version="" pod_version=""

  local_version="$(local_build_implementation_version)"
  [[ -n "${local_version}" ]] || { echo "Unable to determine local build version for verification" >&2; return 1; }

  log "Verifying local-build version on each consensus node (expected ${local_version})"
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"

  for node in "${nodes[@]}"; do
    pod="network-${node}-0"
    pod_version="$(consensus_pod_implementation_version "${pod}" || true)"
    if [[ "${pod_version}" == "${local_version}" ]]; then
      echo "  ${pod}: ${pod_version} OK"
    else
      echo "  ${pod}: expected ${local_version}, found ${pod_version:-unknown}" >&2
      return 1
    fi
  done
}

run_command_with_timeout() {
  local timeout_secs="$1"
  shift
  local cmd_pid="" start_ts elapsed

  "$@" &
  cmd_pid=$!
  start_ts="$(date +%s)"

  while kill -0 "${cmd_pid}" >/dev/null 2>&1; do
    elapsed=$(( $(date +%s) - start_ts ))
    if (( elapsed >= timeout_secs )); then
      log "Command exceeded timeout (${timeout_secs}s); terminating PID ${cmd_pid}"
      pkill -TERM -P "${cmd_pid}" >/dev/null 2>&1 || true
      kill -TERM "${cmd_pid}" >/dev/null 2>&1 || true
      sleep 5
      pkill -KILL -P "${cmd_pid}" >/dev/null 2>&1 || true
      kill -KILL "${cmd_pid}" >/dev/null 2>&1 || true
      wait "${cmd_pid}" >/dev/null 2>&1 || true
      return 124
    fi
    sleep 5
  done

  wait "${cmd_pid}"
}

# True when builds.hedera.com serves the release build (zip and checksum) that
# solo downloads for the tag.
release_build_published() {
  local series="$1" tag="$2"
  local url="https://builds.hedera.com/node/software/v${series}/build-${tag}"
  local ext
  for ext in zip sha384; do
    curl -fsSI --retry 3 --retry-delay 2 --connect-timeout 10 --max-time 30 \
      "${url}.${ext}" </dev/null >/dev/null 2>&1 || return 1
  done
}

# === Step 1 ====================================================================
# Read version.txt -> extract MAJOR.MINOR -> previous minor -> latest matching
# tag by semver precedence (release or RC) whose build is published; that tag is
# the BASELINE (source) version the network is first deployed at. The upgrade
# TARGET is always the local build staged via --local-build-path; its real
# version comes from HederaNode.jar's manifest.
compute_versions() {
  local raw major_minor major minor prev_series prev_tag
  raw="$(cat "${REPO_ROOT}/version.txt")"
  major_minor="$(printf '%s' "${raw}" | cut -d. -f1,2)"
  major="${major_minor%.*}"
  minor="${major_minor#*.}"
  prev_series="${major}.$((minor - 1))"

  log "version.txt   : ${raw}"
  log "current series: ${major_minor}"
  log "previous series: ${prev_series}"

  log "Fetching tags to resolve latest v${prev_series}.* release/rc"
  git -C "${REPO_ROOT}" fetch --tags --quiet

  # Pick the newest tag by semantic-version precedence. Plain `sort -V` ranks a
  # pre-release above its own release (v0.79.2-rc.2 > v0.79.2); semver ranks it
  # below (v0.79.2-rc.2 < v0.79.2 < v0.79.3-rc.1). Turning the pre-release '-'
  # into '~' gives semver order, because `sort -V` sorts '~' before everything,
  # even the end of the string.
  # A tag can exist days before solo can download its build, so skip those.
  local tag
  prev_tag=""
  while IFS= read -r tag; do
    if release_build_published "${prev_series}" "${tag}"; then
      prev_tag="${tag}"
      break
    fi
    log "Skipping ${tag}: its build is not published yet"
  done < <(git -C "${REPO_ROOT}" tag -l "v${prev_series}.*" | sed 's/-/~/' | sort -rV | sed 's/~/-/')

  TARGET_VERSION="$(local_build_implementation_version)"
  [[ -n "${TARGET_VERSION}" ]] || {
    echo "Unable to read Implementation-Version from ${LOCAL_BUILD_PATH}/apps/HederaNode.jar" >&2
    return 1
  }

  if [[ -n "${prev_tag}" ]]; then
    # Normal path: a published previous-minor release exists; solo downloads it
    # by tag for the baseline deploy/setup.
    BASELINE_MODE="release-tag"
    DEPLOY_RELEASE_TAG="${prev_tag}"
    DEPLOY_VERSION_LABEL="${prev_tag}"
    BASELINE_DESC="${prev_tag} (latest released v${prev_series}.* tag)"
  else
    # Fallback: no v${prev_series}.* tag with a published build yet — the window
    # between a version roll and the previous minor's first published build.
    # Build the previous minor's release/${prev_series} branch from source and
    # deploy it as the baseline via --local-build-path (a git branch is not a
    # valid --release-tag, and solo does not build from source itself).
    log "No published v${prev_series}.* build found; falling back to a release/${prev_series} source build"
    build_baseline_from_release_branch "${prev_series}"
  fi

  configure_baseline_tss
  configure_block_stream_props

  log "Migration source (baseline): ${BASELINE_DESC}"
  log "Migration target           : ${TARGET_VERSION} (local build at ${LOCAL_BUILD_PATH})"
}

# Solo's default application.properties sets blockStream.streamMode=RECORDS next to
# tss.hintsEnabled=true. In RECORDS mode the node skips all TSS work, so a TSS-enabled
# baseline never advances its genesis hinTS state, which the upgrade target then
# rejects as "legacy" state (V079HintsSchema). Use the baseline's production default instead:
#   baseline < 0.80  : BOTH   (block stream alongside the record stream)
#   baseline >= 0.80 : BLOCKS (block stream only) with real, not mock, signatures
# Only called for baselines that keep TSS on; sets BASELINE_APP_PROPS and BASELINE_STREAMS_BLOCKS.
configure_baseline_stream_mode() {
  local label="${DEPLOY_VERSION_LABEL#v}"
  local series
  series="$(cut -d. -f1,2 <<<"${label}")"

  BASELINE_APP_PROPS="${WORK_DIR}/baseline-application.properties"
  if [[ "$(printf '%s\n' "0.80" "${series}" | sort -V | head -n 1)" == "0.80" ]]; then
    printf '%s\n' \
      "blockStream.streamMode=BLOCKS" \
      "tss.forceMockSignatures=false" > "${BASELINE_APP_PROPS}"
    BASELINE_STREAMS_BLOCKS="true"
    log "Baseline ${series} >= 0.80: deploying with blockStream.streamMode=BLOCKS, tss.forceMockSignatures=false"
  else
    printf '%s\n' "blockStream.streamMode=BOTH" > "${BASELINE_APP_PROPS}"
    log "Baseline ${series} < 0.80: deploying with blockStream.streamMode=BOTH"
  fi
}

# Reads the baseline's TSS library (hedera-cryptography) version and, when it is
# older than MIN_MIGRATABLE_TSS_LIBRARY_VERSION, writes node properties that keep
# TSS off on the baseline. Leaves the baseline's own defaults when the version
# cannot be determined.
configure_baseline_tss() {
  local versions_file="hiero-dependency-versions/build.gradle.kts"
  local versions crypto_version

  if [[ "${BASELINE_MODE}" == "local-build" ]]; then
    versions="$(cat "${BASELINE_WORKTREE}/${versions_file}" 2>/dev/null || true)"
  else
    versions="$(git -C "${REPO_ROOT}" show "${DEPLOY_RELEASE_TAG}:${versions_file}" 2>/dev/null || true)"
  fi
  crypto_version="$(grep -oE 'val hederaCryptography = "[^"]+"' <<<"${versions}" | cut -d'"' -f2 || true)"

  if [[ -z "${crypto_version}" ]]; then
    log "WARN: could not read the baseline's TSS library version; keeping its TSS defaults"
    return 0
  fi
  if [[ "$(printf '%s\n' "${MIN_MIGRATABLE_TSS_LIBRARY_VERSION}" "${crypto_version}" | sort -V | head -n 1)" \
      == "${MIN_MIGRATABLE_TSS_LIBRARY_VERSION}" ]]; then
    log "Baseline TSS library ${crypto_version}: keeping the baseline's TSS defaults"
    configure_baseline_stream_mode
    return 0
  fi

  BASELINE_APP_PROPS="${WORK_DIR}/baseline-application.properties"
  printf '%s\n' \
    "tss.hintsEnabled=false" \
    "tss.historyEnabled=false" \
    "tss.wrapsEnabled=false" > "${BASELINE_APP_PROPS}"
  log "Baseline TSS library ${crypto_version} predates ${MIN_MIGRATABLE_TSS_LIBRARY_VERSION}: deploying the baseline with TSS off"
}

# Fallback baseline: build the previous minor's release/<prev_series> branch from
# source in a detached git worktree (so the primary checkout — which holds the
# upgrade-target build in hedera-node/data — is untouched) and stage it as the
# baseline local build. Sets BASELINE_MODE=local-build plus BASELINE_BUILD_PATH,
# BASELINE_WORKTREE, DEPLOY_VERSION_LABEL and BASELINE_DESC.
build_baseline_from_release_branch() {
  local prev_series="${1}"
  local branch="release/${prev_series}"
  local baseline_version=""

  # `git worktree add` wants a path that does not exist yet.
  BASELINE_WORKTREE="$(mktemp -d "${TMPDIR:-/tmp}/solo-migration-baseline.XXXXXX")"
  rm -rf "${BASELINE_WORKTREE}"

  log "Fetching ${branch}"
  git -C "${REPO_ROOT}" fetch --quiet origin "${branch}" || {
    echo "Unable to fetch ${branch}; cannot build previous-minor baseline" >&2
    return 1
  }

  log "Adding detached worktree for ${branch} at ${BASELINE_WORKTREE}"
  git -C "${REPO_ROOT}" worktree add --quiet --detach "${BASELINE_WORKTREE}" FETCH_HEAD

  log "Building ${branch} baseline (./gradlew assemble) — this takes several minutes"
  # No ionice/nice here: this driver also runs on macOS (ionice is Linux-only).
  ( cd "${BASELINE_WORKTREE}" && ./gradlew assemble )

  BASELINE_BUILD_PATH="${BASELINE_WORKTREE}/hedera-node/data"
  validate_local_build_path "${BASELINE_BUILD_PATH}" || {
    echo "release/${prev_series} build did not produce ${BASELINE_BUILD_PATH}/apps/HederaNode.jar + lib" >&2
    return 1
  }

  baseline_version="$(build_implementation_version "${BASELINE_BUILD_PATH}")"
  BASELINE_MODE="local-build"
  # `network deploy --release-tag` needs a valid semver LABEL (no download); use
  # the previous series' .0 so version-gated features match the baseline series.
  DEPLOY_VERSION_LABEL="v${prev_series}.0"
  DEPLOY_RELEASE_TAG="${branch}"   # for logs only; not passed to solo in this mode
  BASELINE_DESC="${branch} source build (${baseline_version:-unknown}) via --local-build-path"

  log "Built ${branch} baseline: ${baseline_version:-unknown} at ${BASELINE_BUILD_PATH}"
}

# === Block Node ================================================================
# Properties that make the baseline CN publish blocks (alongside records) to the BN, and
# that the upgraded build runs with. Mock block signatures keep the BN's verification on the
# RSA roster seeded below, so it needs no TSS bootstrap parameters; hinTS/history still run.
configure_block_stream_props() {
  [[ "${ENABLE_BLOCK_NODE}" == "true" ]] || return 0
  [[ -n "${BASELINE_APP_PROPS}" ]] || BASELINE_APP_PROPS="${WORK_DIR}/baseline-application.properties"
  printf '%s\n' \
    "blockStream.streamMode=BOTH" \
    "blockStream.writerMode=FILE_AND_GRPC" \
    "blockStream.enableCutover=false" \
    "tss.forceMockSignatures=true" >> "${BASELINE_APP_PROPS}"

  # Solo replaces application.properties on upgrade, so the target's properties are passed
  # explicitly. The first lines preserve Solo's local-network settings.
  UPGRADE_APP_PROPS="${WORK_DIR}/upgrade-application.properties"
  printf '%s\n' \
    "contracts.chainId=298" \
    "nodes.gossipFqdnRestricted=false" \
    "nodes.nodeRewardsEnabled=false" \
    "blockStream.streamMode=BLOCKS" \
    "blockStream.writerMode=FILE_AND_GRPC" \
    "blockStream.enableCutover=false" \
    "tss.forceMockSignatures=true" > "${UPGRADE_APP_PROPS}"
}

# Builds the RSA bootstrap roster from each CN's gossip public key so the BN can verify the
# mock-signed blocks.
generate_rsa_bootstrap_roster_json() {
  require_cmd openssl
  local node node_idx node_id pem hex entries="" nodes=()
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    node_idx="${node#node}"
    node_id="$((node_idx - 1))"
    pem="$(kubectl -n "${SOLO_NAMESPACE}" exec "network-${node}-0" -c root-container -- \
      cat "${HAPI_PATH}/data/keys/s-public-node${node_idx}.pem" 2>/dev/null || true)"
    hex="$(printf '%s' "${pem}" | openssl x509 -pubkey -noout 2>/dev/null \
      | openssl pkey -pubin -outform DER 2>/dev/null | od -An -v -tx1 | tr -d ' \n')"
    if [[ -z "${hex}" ]]; then
      echo "Failed to read the gossip public key of ${node}" >&2
      return 1
    fi
    [[ -n "${entries}" ]] && entries+=","
    if [[ "${node_id}" == "0" ]]; then
      entries+=$'\n    {"RSAPubKey": "'"${hex}"'"}'
    else
      entries+=$'\n    {"nodeId": "'"${node_id}"'", "RSAPubKey": "'"${hex}"'"}'
    fi
  done
  RSA_BOOTSTRAP_ROSTER_FILE="${WORK_DIR}/rsa-bootstrap-roster.json"
  printf '{\n  "nodeAddress": [%s\n  ]\n}\n' "${entries}" > "${RSA_BOOTSTRAP_ROSTER_FILE}"
  log "Generated RSA bootstrap roster (${#nodes[@]} entries)"
}

write_block_node_values() {
  local roster_indented
  roster_indented="$(sed 's/^/          /' "${RSA_BOOTSTRAP_ROSTER_FILE}")"
  BLOCK_NODE_VALUES_FILE="${WORK_DIR}/block-node-values.yaml"
  cat > "${BLOCK_NODE_VALUES_FILE}" <<EOF
blockNode:
  config:
    BLOCK_NODE_EARLIEST_MANAGED_BLOCK: "${BLOCK_NODE_EARLIEST_MANAGED_BLOCK}"
    BACKFILL_START_BLOCK: "${BLOCK_NODE_EARLIEST_MANAGED_BLOCK}"
    APP_STATE_RSA_BOOTSTRAP_FILE_PATH: "/opt/hiero/block-node/data/live/rsa-bootstrap-roster.json"
  initContainers:
    - name: init-storage-dirs
      image: "${BLOCK_NODE_INIT_IMAGE}"
      imagePullPolicy: IfNotPresent
      command:
        - sh
        - -c
        - |
          mkdir -p /live-pvc/live-data && \\
          chown 2000:2000 /live-pvc/live-data && \\
          chmod 700 /live-pvc/live-data && \\
          mkdir -p /archive-pvc/archive-data && \\
          chown 2000:2000 /archive-pvc/archive-data && \\
          chmod 700 /archive-pvc/archive-data && \\
          chown 2000:2000 /application-state-pvc && \\
          chmod 700 /application-state-pvc
      volumeMounts:
        - name: live-storage
          mountPath: /live-pvc
        - name: archive-storage
          mountPath: /archive-pvc
        - name: application-state-storage
          mountPath: /application-state-pvc
    - name: seed-rsa-bootstrap-roster
      image: "${BLOCK_NODE_INIT_IMAGE}"
      imagePullPolicy: IfNotPresent
      command:
        - sh
        - -c
        - |
          cat > /live-pvc/live-data/rsa-bootstrap-roster.json <<'ROSTER'
${roster_indented}
          ROSTER
          chown 2000:2000 /live-pvc/live-data/rsa-bootstrap-roster.json
          chmod 644 /live-pvc/live-data/rsa-bootstrap-roster.json
      volumeMounts:
        - name: live-storage
          mountPath: /live-pvc
EOF
}

# Importer settings: keep reading record files from the baseline, and switch to the BN once the
# upgraded build stops writing them.
write_mirror_values_override() {
  MIRROR_VALUES_FILE="${WORK_DIR}/mirror-values.yaml"
  cat > "${MIRROR_VALUES_FILE}" <<EOF
importer:
  env:
    HIERO_MIRROR_IMPORTER_DOWNLOADER_RECORD_ENABLED: 'true'
    HIERO_MIRROR_IMPORTER_BLOCK_ENABLED: 'false'
    HIERO_MIRROR_IMPORTER_BLOCK_SOURCETYPE: 'BLOCK_NODE'
    HIERO_MIRROR_IMPORTER_BLOCK_CUTOVER_ENABLED: 'true'
    HIERO_MIRROR_IMPORTER_BLOCK_CUTOVER_HAPIVERSION: '${MIRROR_BLOCK_CUTOVER_HAPIVERSION}'
    HIERO_MIRROR_IMPORTER_BLOCK_NODES_0_ENDPOINTS_0_HOST: 'block-node-${BLOCK_NODE_ID}.${SOLO_NAMESPACE}.svc.cluster.local'
    HIERO_MIRROR_IMPORTER_BLOCK_NODES_0_ENDPOINTS_0_PORT: '${BLOCK_NODE_GRPC_PORT}'
EOF
}

deploy_block_node() {
  [[ -n "${BLOCK_NODE_VERSION}" ]] || {
    echo "block-node-version is missing from ${CITR_ENV_FILE}" >&2
    return 1
  }
  generate_rsa_bootstrap_roster_json || return 1
  write_block_node_values

  local node mapping="" nodes=()
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    [[ -n "${mapping}" ]] && mapping+=","
    mapping+="${node}=1"
  done

  log "Deploying Block Node ${BLOCK_NODE_ID} ${BLOCK_NODE_VERSION} (priority '${mapping}')"
  solo block node add \
    --deployment "${SOLO_DEPLOYMENT}" \
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}" \
    --quiet-mode \
    --force-port-forward false \
    --priority-mapping "${mapping}" \
    --chart-version "${BLOCK_NODE_VERSION}" \
    --values-file "${BLOCK_NODE_VALUES_FILE}"
  kubectl -n "${SOLO_NAMESPACE}" wait --for=condition=ready "pod/block-node-${BLOCK_NODE_ID}-0" \
    --timeout="${BLOCK_NODE_READY_TIMEOUT_SECS}s"
}

# Passes once every consensus node has reported the BN as an in-range streaming target in
# a comms-log line stamped at/after $1 (UTC, CN-log timestamp format; empty = whole log).
wait_for_cn_streaming_to_block_node() {
  local since="${1:-}" what="${2:-}" node pod view
  local nodes=() pending=() deadline=$((SECONDS + BLOCK_NODE_STREAMING_TIMEOUT_SECS))
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  log "Waiting for every CN to stream to the Block Node ${what} (up to ${BLOCK_NODE_STREAMING_TIMEOUT_SECS}s)"
  while (( SECONDS < deadline )); do
    pending=()
    for node in "${nodes[@]}"; do
      pod="network-${node}-0"
      view="$(kubectl -n "${SOLO_NAMESPACE}" exec "${pod}" -c root-container -- sh -c \
        "awk -v ts='${since}' 'ts == \"\" || \$0 >= ts' '${CN_BLOCK_NODE_COMMS_LOG}' 2>/dev/null \
          | grep -aE 'available for streaming \(wantedBlock|block out of range|No block nodes available for streaming' | tail -1" \
        2>/dev/null || true)"
      [[ "${view}" == *"available for streaming (wantedBlock"* ]] || pending+=("${node}")
    done
    if (( ${#pending[@]} == 0 )); then
      log "  all ${#nodes[@]} consensus nodes are streaming to the Block Node ${what}"
      return 0
    fi
    sleep 5
  done
  echo "FAIL: ${pending[*]} did not report the Block Node in range ${what} within ${BLOCK_NODE_STREAMING_TIMEOUT_SECS}s" >&2
  for node in "${pending[@]}"; do
    kubectl -n "${SOLO_NAMESPACE}" exec "network-${node}-0" -c root-container -- \
      tail -n 20 "${CN_BLOCK_NODE_COMMS_LOG}" >&2 2>&1 || true
  done
  return 1
}

# Solo creates the per-node data ConfigMaps through the Kubernetes API during `block node add`,
# without Helm ownership metadata, so the helm upgrade behind `consensus network upgrade` would
# abort with "invalid ownership metadata". Stamp the adoption keys first (see the same helper in
# the three-stage cutover script).
adopt_node_data_config_maps_into_helm() {
  local helm_release="solo-deployment" node cm helm_version ownership_patch
  local nodes=() config_maps=(network-node-data-config-cm)
  helm_version="$(helm version --short)"
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    config_maps+=("network-${node}-data-config-cm")
  done
  log "Adopting consensus ConfigMaps for Helm updates"
  for cm in "${config_maps[@]}"; do
    kubectl -n "${SOLO_NAMESPACE}" get configmap "${cm}" >/dev/null 2>&1 || continue
    kubectl -n "${SOLO_NAMESPACE}" label configmap "${cm}" \
      "app.kubernetes.io/managed-by=Helm" --overwrite >/dev/null
    kubectl -n "${SOLO_NAMESPACE}" annotate configmap "${cm}" \
      "meta.helm.sh/release-name=${helm_release}" \
      "meta.helm.sh/release-namespace=${SOLO_NAMESPACE}" --overwrite >/dev/null
    if [[ "${helm_version}" == v4.* ]]; then
      ownership_patch="$(kubectl -n "${SOLO_NAMESPACE}" get configmap "${cm}" --show-managed-fields -o json \
        | jq -c -f "${CUTOVER_SCRIPT_DIR}/helm-configmap-ownership.jq")"
      if [[ "${ownership_patch}" != "[]" ]]; then
        kubectl -n "${SOLO_NAMESPACE}" patch configmap "${cm}" --type=json \
          --patch "${ownership_patch}" >/dev/null
      fi
    fi
  done
}

# Solo's upgrade still rewrites application.properties from its template, so merge the
# target's properties back in (key by key) while the nodes are stopped.
reapply_application_property_overrides() {
  local properties_file="$1" node pod
  local nodes=()
  local remote_overrides="/tmp/migration-application-overrides.properties"
  local app_properties="${HAPI_PATH}/data/config/application.properties"
  log "Reapplying $(basename "${properties_file}") after Solo-generated property overrides"
  IFS=',' read -r -a nodes <<< "${NODE_ALIASES}"
  for node in "${nodes[@]}"; do
    pod="network-${node}-0"
    kubectl -n "${SOLO_NAMESPACE}" cp "${properties_file}" "${pod}:${remote_overrides}" -c root-container
    kubectl -n "${SOLO_NAMESPACE}" exec "${pod}" -c root-container -- sh -lc "
      set -eu
      app='${app_properties}'
      overrides='${remote_overrides}'
      merged=\"\${app}.migration-merged\"
      cp \"\${app}\" \"\${merged}\"
      while IFS= read -r line || [ -n \"\${line}\" ]; do
        case \"\${line}\" in
          ''|'#'*) continue ;;
        esac
        key=\${line%%=*}
        grep -v -F \"\${key}=\" \"\${merged}\" > \"\${merged}.next\" || true
        mv \"\${merged}.next\" \"\${merged}\"
        printf '%s\n' \"\${line}\" >> \"\${merged}\"
      done < \"\${overrides}\"
      cat \"\${merged}\" > \"\${app}\"
      rm -f \"\${merged}\" \"\${overrides}\"
    "
  done
}

# === Step 2 ====================================================================
# kind + solo prereqs.
create_cluster() {
  log "Deleting existing Kind cluster ${SOLO_CLUSTER_NAME} (if any)"
  kind delete cluster -n "${SOLO_CLUSTER_NAME}" >/dev/null 2>&1 || true

  log "Creating Kind cluster ${SOLO_CLUSTER_NAME}"
  kind create cluster -n "${SOLO_CLUSTER_NAME}"
  CLUSTER_CREATED_THIS_RUN="true"
}

configure_solo() {
  local consensus_node_count
  consensus_node_count="$(awk -F',' '{print NF}' <<< "${NODE_ALIASES}")"

  log "solo init"
  solo init

  log "Configuring Solo deployment ${SOLO_DEPLOYMENT} (${consensus_node_count} CNs)"
  solo cluster-ref config connect \
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}" \
    --context "kind-${SOLO_CLUSTER_NAME}"

  solo deployment config create \
    --namespace "${SOLO_NAMESPACE}" \
    --deployment "${SOLO_DEPLOYMENT}"

  solo deployment cluster attach \
    --deployment "${SOLO_DEPLOYMENT}" \
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}" \
    --num-consensus-nodes "${consensus_node_count}"
}

setup_cluster_prereqs() {
  log "Installing Solo cluster prerequisites (MinIO operator, ClusterRole, etc.)"
  solo cluster-ref config setup \
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}" \
    --cluster-setup-namespace "${SOLO_CLUSTER_SETUP_NAMESPACE}"
}

# A blocks-only baseline writes no record files, so, as in production, the mirror
# node reads blocks from a block node. Added before the CNs so Solo points them at it.
add_block_node() {
  : "${BLOCK_NODE_VERSION:?block-node-version is missing from ${CITR_ENV_FILE}}"
  log "Adding Block Node ${BLOCK_NODE_VERSION}"
  # Solo can't see that TSS is on before the CNs exist; without the overlay the block
  # node's heap runs out on the genesis WRAPS proof.
  solo block node add \
    --deployment "${SOLO_DEPLOYMENT}" \
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}" \
    --chart-version "${BLOCK_NODE_VERSION}" \
    --consensus-node-version "${DEPLOY_VERSION_LABEL}" \
    --block-node-tss-overlay
}

# Mirror node values for a blocks-only baseline: the importer reads blocks from the
# block node instead of record and balance files, and gets enough memory for block 0,
# which carries the genesis WRAPS proof (Solo's 220Mi default is OOM-killed on it).
write_blocks_mirror_values() {
  local values_file="$1"
  cat > "${values_file}" <<EOF
importer:
  config:
    hiero:
      mirror:
        importer:
          block:
            enabled: true
            sourceType: BLOCK_NODE
            nodes:
              - endpoints:
                  - host: block-node-1.${SOLO_NAMESPACE}.svc.cluster.local
          downloader:
            balance:
              enabled: false
            record:
              enabled: false
  resources:
    requests:
      memory: 512Mi
    limits:
      memory: 1Gi
EOF
}

# Deploy the baseline 3-node consensus network at the previous-minor tag and
# attach a Mirror Node with the pinger enabled.
deploy_baseline() {
  log "Deploying baseline consensus network: ${BASELINE_DESC}"

  if [[ "${BASELINE_STREAMS_BLOCKS}" == "true" ]]; then
    add_block_node
  fi

  solo keys consensus generate \
    --gossip-keys \
    --tls-keys \
    --deployment "${SOLO_DEPLOYMENT}" \
    --node-aliases "${NODE_ALIASES}"

  # `--pvcs true` is required because step 3 uses `consensus network upgrade
  # --local-build-path`, which stages new JARs through persistent volumes that
  # must survive the upgrade-driven pod restarts.
  #
  # `--release-tag` on `network deploy` is a semver version LABEL only (it drives
  # version gating + the remote-config version, not an artifact download), so in
  # local-build mode DEPLOY_VERSION_LABEL is the previous series' .0.
  #
  # Solo merges --application-properties into its own defaults.
  local deploy_cmd=(
    solo consensus network deploy
    --deployment "${SOLO_DEPLOYMENT}"
    --node-aliases "${NODE_ALIASES}"
    --pvcs true
    --release-tag "${DEPLOY_VERSION_LABEL}"
  )
  if [[ -n "${BASELINE_APP_PROPS}" ]]; then
    deploy_cmd+=(--application-properties "${BASELINE_APP_PROPS}")
  fi
  "${deploy_cmd[@]}"

  # Stage the baseline software: a published release (downloaded by tag) or, in
  # the fallback, the release/<prev> build we compiled, staged onto the nodes
  # directly via --local-build-path (`node setup` is where the JARs land).
  if [[ "${BASELINE_MODE}" == "local-build" ]]; then
    solo consensus node setup \
      --deployment "${SOLO_DEPLOYMENT}" \
      --node-aliases "${NODE_ALIASES}" \
      --local-build-path "${BASELINE_BUILD_PATH}"
  else
    solo consensus node setup \
      --deployment "${SOLO_DEPLOYMENT}" \
      --node-aliases "${NODE_ALIASES}" \
      --release-tag "${DEPLOY_RELEASE_TAG}"
  fi

  solo consensus node start \
    --deployment "${SOLO_DEPLOYMENT}" \
    --node-aliases "${NODE_ALIASES}" \
    --force-port-forward false

  wait_for_consensus_pods_ready 600
  wait_for_haproxy_ready 600

  if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
    deploy_block_node
    wait_for_cn_streaming_to_block_node "" "before the upgrade"
  fi

  local mirror_version="${MIRROR_NODE_VERSION}"
  if [[ "${BASELINE_STREAMS_BLOCKS}" == "true" ]]; then
    mirror_version="${BLOCKS_MIRROR_NODE_VERSION:?bn-mirror-node-version is missing from ${CITR_ENV_FILE}}"
  fi
  log "Adding Mirror Node ${mirror_version:-(solo default)} (with Pinger enabled)"
  # Race-fix for Apple Silicon: the mirror-1-web3 Spring Boot JVM cold-starts
  # in ~3-5 min under Rosetta translation, but the chart's default web3 probes
  # are way too tight for that:
  #   - startupProbe: failureThreshold=60, period=1s  -> 60s of runway before
  #     kubelet sends SIGKILL (exit 137) and the pod restart-loops
  #   - liveness/readiness: initialDelay=0, failureThreshold=60, period=1s
  # The startupProbe is the actual gatekeeper; while it is in effect the
  # liveness probe is suspended. Native amd64 Linux CI doesn't need this
  # patch (JVM cold-start fits within the default 60s), but the patch is
  # harmless there. As soon as solo's helm install creates the deployment,
  # bump all three probes so the JVM has up to ~5 min of cold-start headroom.
  ( deadline=$((SECONDS + 600))
    while (( SECONDS < deadline )); do
      if kubectl -n "${SOLO_NAMESPACE}" get deployment mirror-1-web3 >/dev/null 2>&1; then
        kubectl -n "${SOLO_NAMESPACE}" patch deployment mirror-1-web3 --type=json -p='[
          {"op":"replace","path":"/spec/template/spec/containers/0/startupProbe/failureThreshold","value":300},
          {"op":"replace","path":"/spec/template/spec/containers/0/livenessProbe/initialDelaySeconds","value":60},
          {"op":"replace","path":"/spec/template/spec/containers/0/livenessProbe/failureThreshold","value":120},
          {"op":"replace","path":"/spec/template/spec/containers/0/readinessProbe/initialDelaySeconds","value":60},
          {"op":"replace","path":"/spec/template/spec/containers/0/readinessProbe/failureThreshold","value":120}
        ]' >/dev/null 2>&1 && log "Patched mirror-1-web3 probes (startup=300, liveness/readiness delay=60s threshold=120)" && exit 0
      fi
      sleep 2
    done
    log "WARN: mirror-1-web3 did not appear within 10 min; probe-patch helper exiting" ) &
  local _web3_patch_pid=$!

  local mirror_cmd=(
    solo mirror node add
    --deployment "${SOLO_DEPLOYMENT}"
    --cluster-ref "kind-${SOLO_CLUSTER_NAME}"
    --pinger
  )
  if [[ -n "${mirror_version}" ]]; then
    mirror_cmd+=(--mirror-node-version "${mirror_version}")
  fi
  if [[ "${BASELINE_STREAMS_BLOCKS}" == "true" ]]; then
    write_blocks_mirror_values "${WORK_DIR}/mirror-blocks-values.yaml"
    mirror_cmd+=(--values-file "${WORK_DIR}/mirror-blocks-values.yaml")
  fi
  if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
    write_mirror_values_override
    mirror_cmd+=(--values-file "${MIRROR_VALUES_FILE}")
  fi
  "${mirror_cmd[@]}"

  wait "${_web3_patch_pid}" 2>/dev/null || true
}

# === Step 3 ====================================================================
# Upgrade the running consensus network to the local build (current branch
# checkout), then verify each CN is actually running the local build's
# HederaNode.jar.
upgrade_to_local() {
  log "Upgrading consensus network: ${DEPLOY_RELEASE_TAG} -> ${TARGET_VERSION} (local build)"

  # Intentionally NO --upgrade-version here. As of solo v0.79.0 the flag is
  # optional (only --deployment is required for `consensus network upgrade`),
  # and when it IS passed solo HEAD-checks
  # https://builds.hedera.com/node/software/vX.Y/build-<version>.zip and fails
  # the whole command if that artifact doesn't exist — which is always the
  # case for an in-development -SNAPSHOT version, and is why this script used
  # to pass a confusing released-tag stand-in. Omitting the flag alongside
  # --local-build-path is explicitly supported: solo's fetchPlatformSoftware
  # (src/commands/node/tasks.ts) falls through to uploading the local build
  # whenever localBuildPath is set, and skips the platform swap only when
  # BOTH the flag and the local build path are absent.
  local upgrade_cmd=(
    solo consensus network upgrade
    --deployment "${SOLO_DEPLOYMENT}"
    --node-aliases "${NODE_ALIASES}"
    --local-build-path "${LOCAL_BUILD_PATH}"
    --quiet-mode
    --force
  )

  if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
    # Keep the nodes stopped until the target's properties are merged back in, then start them.
    adopt_node_data_config_maps_into_helm
    upgrade_cmd+=(--application-properties "${UPGRADE_APP_PROPS}" --skip-node-start)
  fi

  run_command_with_timeout "${SOLO_UPGRADE_TIMEOUT_SECS}" "${upgrade_cmd[@]}"

  if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
    reapply_application_property_overrides "${UPGRADE_APP_PROPS}"
    UPGRADE_STARTED_UTC="$(date -u '+%Y-%m-%d %H:%M:%S')"
    solo consensus node start \
      --deployment "${SOLO_DEPLOYMENT}" \
      --node-aliases "${NODE_ALIASES}" \
      --force-port-forward false
  fi

  log "Waiting for post-upgrade pod readiness"
  wait_for_consensus_pods_ready 600
  wait_for_haproxy_ready 600

  log "Verifying every consensus node is running the local build"
  verify_local_build_on_consensus_nodes

  if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
    # Only comms-log lines from after the restart count, so a pre-upgrade line cannot pass this.
    wait_for_cn_streaming_to_block_node "${UPGRADE_STARTED_UTC}" "after the upgrade"
  fi
}

# === Step 4 + 4a ===============================================================
# Submit a CryptoCreate via the Hedera SDK against the upgraded consensus
# network, then poll the Mirror Node REST API until it reports the transaction
# with `result == "SUCCESS"`. Finally, scan the mirror importer's log for any
# ERROR-level lines as the 4a "no errors in the log" check.
step4_crypto_create_smoke() {
  log "Step 4: CryptoCreate smoke test (SDK -> consensus, then poll mirror REST)"
  require_cmd node
  require_cmd npm

  # 1) Port-forward CN gRPC + Mirror REST. Kill any stale forwards first.
  pkill -f "kubectl.*port-forward.*haproxy-node1-svc.*${CN_GRPC_LOCAL_PORT}" >/dev/null 2>&1 || true
  pkill -f "kubectl.*port-forward.*mirror-1-rest.*${MIRROR_REST_LOCAL_PORT}" >/dev/null 2>&1 || true
  sleep 1

  log "Port-forwarding haproxy-node1-svc -> 127.0.0.1:${CN_GRPC_LOCAL_PORT}"
  nohup kubectl -n "${SOLO_NAMESPACE}" port-forward \
    svc/haproxy-node1-svc "${CN_GRPC_LOCAL_PORT}:non-tls-grpc-client-port" \
    > "${WORK_DIR}/pf-grpc.log" 2>&1 < /dev/null &
  local _pf_grpc=$!

  log "Port-forwarding mirror-1-rest -> 127.0.0.1:${MIRROR_REST_LOCAL_PORT}"
  nohup kubectl -n "${SOLO_NAMESPACE}" port-forward \
    svc/mirror-1-rest "${MIRROR_REST_LOCAL_PORT}:http" \
    > "${WORK_DIR}/pf-rest.log" 2>&1 < /dev/null &
  local _pf_rest=$!

  local p deadline
  for p in "${CN_GRPC_LOCAL_PORT}" "${MIRROR_REST_LOCAL_PORT}"; do
    deadline=$((SECONDS + 30))
    while (( SECONDS < deadline )); do
      (: </dev/tcp/127.0.0.1/$p) >/dev/null 2>&1 && break
      sleep 1
    done
    if ! (: </dev/tcp/127.0.0.1/$p) >/dev/null 2>&1; then
      kill "${_pf_grpc}" "${_pf_rest}" >/dev/null 2>&1 || true
      echo "Port ${p} did not become reachable" >&2
      return 1
    fi
  done

  # 2) Install @hashgraph/sdk into WORK_DIR (one-time per script run). The
  #    JS lives at ${SCRIPT_DIR}/crypto-create-smoke.mjs; copy it into WORK_DIR
  #    so Node resolves `@hashgraph/sdk` from WORK_DIR/node_modules (ESM
  #    resolution walks up from the script's directory).
  if [[ ! -d "${WORK_DIR}/node_modules/@hashgraph/sdk" ]]; then
    log "Installing @hashgraph/sdk into ${WORK_DIR} (one-time, ~30s)"
    (
      cd "${WORK_DIR}"
      cat > package.json <<'PKG'
{ "name": "smoke", "version": "0.0.0", "private": true, "type": "module" }
PKG
      npm install --no-fund --no-audit @hashgraph/sdk >/dev/null 2>&1
    )
  fi
  cp "${SCRIPT_DIR}/crypto-create-smoke.mjs" "${WORK_DIR}/crypto-create-smoke.mjs"

  log "Running CryptoCreate smoke"
  local rc=0
  (
    cd "${WORK_DIR}"
    GRPC_ENDPOINT="127.0.0.1:${CN_GRPC_LOCAL_PORT}" \
    MIRROR_REST_URL="http://127.0.0.1:${MIRROR_REST_LOCAL_PORT}" \
    OPERATOR_ACCOUNT_ID="${OPERATOR_ACCOUNT_ID}" \
    OPERATOR_PRIVATE_KEY="${OPERATOR_PRIVATE_KEY}" \
    POLL_TIMEOUT_MS="${SMOKE_POLL_TIMEOUT_MS}" \
      node "${WORK_DIR}/crypto-create-smoke.mjs"
  ) || rc=$?

  kill "${_pf_grpc}" "${_pf_rest}" >/dev/null 2>&1 || true

  if (( rc != 0 )); then
    echo "Step 4 (CryptoCreate smoke) FAILED with rc=${rc}" >&2
    return "${rc}"
  fi

  # Step 4a: scan mirror importer log for ERROR-level lines.
  log "Step 4a: scanning mirror importer log for ERROR-level entries"
  local importer_pod errors
  importer_pod="$(kubectl -n "${SOLO_NAMESPACE}" get pods \
    -l 'app.kubernetes.io/component=importer,app.kubernetes.io/instance=mirror-1' \
    -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  if [[ -z "${importer_pod}" ]]; then
    echo "Step 4a: importer pod not found" >&2
    return 1
  fi
  # Spring-Boot log format: `<timestamp> ERROR <pid> --- ...` or `... ERROR <module> ...`.
  local importer_errors="${WORK_DIR}/importer-errors.log" skipped=0
  kubectl -n "${SOLO_NAMESPACE}" logs "${importer_pod}" --tail=-1 2>&1 \
    | grep -E '(^|[^A-Z])ERROR ([0-9]+ --- |[a-z])' > "${importer_errors}" || true
  if [[ "${BASELINE_STREAMS_BLOCKS}" == "true" ]]; then
    # With a block node Solo deploys no MinIO, yet the importer polls for balance files even when they're
    # disabled, and logs each block poll while the upgrade freezes the network; step 4 saw it resume.
    local expected='\.AccountBalancesDownloader |\.CompositeBlockSource Failed to get block from BLOCK_NODE source(: No block node can provide block [0-9]+| org\.hiero\.mirror\.importer\.exception\.BlockStreamException: java\.util\.concurrent\.TimeoutException) *$'
    skipped="$(grep -cE "${expected}" "${importer_errors}" || true)"
    grep -vE "${expected}" "${importer_errors}" > "${importer_errors}.unexpected" || true
    mv "${importer_errors}.unexpected" "${importer_errors}"
  fi
  errors="$(wc -l < "${importer_errors}" | tr -d ' ')"
  if (( errors > 0 )); then
    echo "Step 4a FAIL: ${errors} ERROR line(s) in ${importer_pod} log:" >&2
    head -10 "${importer_errors}" >&2
    return 1
  fi
  log "  ${importer_pod}: 0 ERROR lines in log (${skipped} expected blocks-only lines skipped)"
}

# === Driver ====================================================================
log "Validating prerequisites"
require_cmd kind
require_cmd kubectl
require_cmd solo
require_cmd git
require_cmd unzip
if [[ "${ENABLE_BLOCK_NODE}" == "true" ]]; then
  require_cmd openssl
  require_cmd jq
  require_cmd helm
fi

validate_local_build_path "${LOCAL_BUILD_PATH}" || {
  echo "Invalid LOCAL_BUILD_PATH: ${LOCAL_BUILD_PATH}" >&2
  echo "Expected ${LOCAL_BUILD_PATH}/apps/HederaNode.jar and ${LOCAL_BUILD_PATH}/lib" >&2
  echo "Build it first with: ./gradlew :app:assemble" >&2
  exit 1
}

compute_versions             # Step 1
create_cluster               # Step 2 (prereq: kind cluster)
configure_solo               #         solo init + cluster-ref + deployment
setup_cluster_prereqs        #         MinIO operator
deploy_baseline              #         CN @ prev_tag + MN with pinger
upgrade_to_local            # Step 3 (CN upgrade to local build)
step4_crypto_create_smoke    # Step 4 + 4a (CryptoCreate via SDK + MN log scan)

log "PASS: migration ${BASELINE_DESC} -> ${TARGET_VERSION} (local build) + CryptoCreate smoke completed"
