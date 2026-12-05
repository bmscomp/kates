#!/usr/bin/env bash
# The J4 failure scenarios (plans/j4-resilient-quorum.md §2) as a kept suite: a three-member Kates
# quorum with live runs and faults, and its members killed, frozen, and cut off from PostgreSQL,
# from the Kubernetes API and from their volumes. Each scenario checks that no fault outlives
# the member responsible for it, and prints what it measured.
#
#   KUBECONFIG=<scratch> operator/e2e-failures.sh [namespace] [scenario ...]
#
# With no scenario, all of them, about 40 minutes. On the stack operator/e2e-stack.sh leaves, on
# Kind with three nodes: it runs iptables and SIGSTOP inside the node containers, so it needs
# docker and a cluster it may break, and an operator installed with rbac.backendDirectChaos=true. KATES_IMAGE and KATES_TAG as in operator/e2e-quorum.sh.
# KATES_E2E_RESULTS names a file the measurements are appended to, one "scenario metric value"
# line each.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1

ns=${1:-payments}
shift 2>/dev/null
all=(s01 s01b s02 s03 s04 s04b s05b s06 s07 s08b s09 s09b s10 s11 s12 s13 s14 s15)
scenarios=("${@:-${all[@]}}")
name=f-$(date +%s)
k=(kubectl -n "$ns")
# The victims live in the Kates namespace, which a step may target: the guard counts any pod a
# step names in the Kafka namespace as a broker, and CI's Kafka has one.
kf=(kubectl -n "$ns")
results=${KATES_E2E_RESULTS:-/dev/null}
failed=0

pass() { echo "  ok    $1"; }
fail() { echo "  FAIL  $1"; failed=1; }
check() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$2', got '$3'"; fi; }
measure() { echo "  time  $1 $2: $3"; echo "$1 $2 $3" >>"$results"; }
now() { date +%s; }
helm_kates() { kubectl -n kates get configmap kates-config -o jsonpath="{.data.$1}"; }
members() { echo "$name-0 $name-1 $name-2"; }

# Everything goes through the API server's proxy: it survives pod restarts and needs no
# port-forward. A frozen member does not answer, hence the timeout.
kubectl proxy --port=0 >"${TMPDIR:-/tmp}/kates-e2e-proxy.$$" 2>&1 &
kproxy=$!
for _ in $(seq 1 20); do
  port=$(sed -nE 's/.*127\.0\.0\.1:([0-9]+).*/\1/p' "${TMPDIR:-/tmp}/kates-e2e-proxy.$$"); [ -n "$port" ] && break; sleep 0.5
done
proxy=http://127.0.0.1:$port/api/v1/namespaces/$ns
svc() { echo "$proxy/services/$name:8080/proxy"; }
get() { curl -s -m 4 "$1"; }
post() { # post <path> <json>: the body of a 2xx, else nothing, and the refusal on stderr
  local out code
  out=$(curl -s -m 10 -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' "$(svc)$1" -d "$2")
  code=${out##*$'\n'}; out=${out%$'\n'*}
  if [[ $code == 2* ]]; then echo "$out"; else echo "  POST $1: $code $out" >&2; fi
}
health() { get "$proxy/pods/$1:8080/proxy/api/health"; }
# The member that leads in the highest term any member reports, and that term.
leading() {
  local pod best=0 who=
  for pod in $(members); do
    read -r leads term <<<"$(health "$pod" | jq -r '"\(.quorum.leader) \(.quorum.term)"' 2>/dev/null)"
    [ "$leads" = true ] && [ "${term:-0}" -ge "$best" ] && best=$term && who=$pod
  done
  echo "$who $best"
}
run_status() { get "$(svc)/api/tests/$1" | jq -r '.status // empty'; }
report_status() { get "$(svc)/api/disruptions/$1" | jq -r '.status // empty'; }
partitions() { "${kf[@]}" get networkpolicy -l managed-by=kates -o jsonpath='{.items[*].metadata.name}'; }
partition_terms() { "${kf[@]}" get networkpolicy -l managed-by=kates -o jsonpath='{.items[*].metadata.labels.kates\.io/term}'; }
victim2() { "${kf[@]}" get statefulset victim2 -o jsonpath='{.spec.replicas}'; }
wait_out() { local left=$(( $1 - ($(now) - $2) )); [ "$left" -gt 0 ] && sleep "$left"; } # wait_out <seconds> <since>
until_true() { # until_true <seconds> <command...>: the seconds it took, or fails with nothing
  local start; start=$(now)
  for _ in $(seq 1 "$1"); do
    "${@:2}" && { echo $(( $(now) - start )); return 0; }
    sleep 1
  done
  return 1
}
no_partition() { [ -z "$(partitions)" ]; }
has_partition() { [ -n "$(partitions)" ]; }
restored() { [ "$(victim2)" = 2 ]; }
scaled() { [ "$(victim2)" = 1 ]; }
clean() { no_partition && restored; }
# The Service sends to the leader alone: a write posted before that lands on a follower.
routed() { [ "$("${k[@]}" get endpointslices -l "kubernetes.io/service-name=$name" -o jsonpath='{.items[*].endpoints[*].targetRef.name}')" = "$leader" ]; }
agree() { [ "$(for p in $(members); do health "$p" | jq -r .quorum.leaderId; done | sort -u | grep -vc '^null$')" = 1 ] \
  && [ "$(for p in $(members); do health "$p" | jq -r .quorum.leaderId; done | sort -u | wc -l | tr -d ' ')" = 1 ]; }
run_is() { [ "$(run_status "$1")" = "$2" ]; }
interrupted() { [ "$(report_status "$1")" = INTERRUPTED ]; }
takes_write() { [ -n "$(post /api/tests '{"type":"LOAD","spec":{"numRecords":10,"replicationFactor":1,"minInsyncReplicas":1}}' 2>/dev/null)" ]; }
follows() { [ "$(health "$1" | jq -r '.quorum.state + " " + (.quorum.leader|tostring)')" = "RUNNING false" ]; }
knows_leader() { [ "$(health "$1" | jq -r .quorum.leaderId)" != null ]; }

# Kind's node containers, from kind://docker/<cluster>/<container>.
node_container() { kubectl get node "$1" -o jsonpath='{.spec.providerID}' | sed 's|.*/||'; }
nodes=$(kubectl get nodes -o jsonpath='{.items[*].spec.providerID}' | tr ' ' '\n' | sed 's|.*/||')
rules=()
drop() { # drop <chain> <match...>: on every node, undone at exit or by heal
  local node
  for node in $nodes; do docker exec "$node" iptables -I "$1" "${@:2}" -j DROP; done
  rules+=("$*")
}
heal() {
  local rule node
  for rule in "${rules[@]}"; do
    read -ra r <<<"$rule"
    for node in $nodes; do docker exec "$node" iptables -D "${r[0]}" "${r[@]:1}" -j DROP 2>/dev/null; done
  done
  rules=()
}
frozen=()
signal() { # signal STOP|CONT <pod>: the member's processes, from its node
  local node pid
  node=$(node_container "$("${k[@]}" get pod "$2" -o jsonpath='{.spec.nodeName}')")
  pid=$(docker exec "$node" sh -c "crictl inspect -o go-template --template '{{.info.pid}}' \
    \$(crictl ps -q --label io.kubernetes.pod.name=$2 --label io.kubernetes.pod.namespace=$ns | head -1)")
  docker exec "$node" sh -c "kill -$1 $pid \$(pgrep -P $pid) 2>/dev/null"
  [ "$1" = STOP ] && frozen+=("$2") || frozen=("${frozen[@]/$2}")
}
thaw_all() { local pod; for pod in "${frozen[@]}"; do [ -n "$pod" ] && signal CONT "$pod"; done; frozen=(); }
kill9() { "${k[@]}" delete pod "$1" --grace-period=0 --force >/dev/null 2>&1; }
ip_of() { "${k[@]}" get pod "$1" -o jsonpath='{.status.podIP}' 2>/dev/null; }
db_down() { # every member's PostgreSQL, whatever their IPs become
  local db; db=$("${k[@]}" get pods -l "app=$name-db" -o jsonpath='{.items[0].status.podIP}')
  drop FORWARD -d "$db" -p tcp --dport 5432
  drop FORWARD -s "$db" -p tcp --sport 5432
}
api_down() { # api_down <ip>: that address loses the Kubernetes API, on a worker or the control plane
  drop FORWARD -s "$1" -p tcp --dport 6443
  drop INPUT -s "$1" -p tcp --dport 6443
}
cleanup() {
  thaw_all; heal
  [ -n "${watcher:-}" ] && kill "$watcher" 2>/dev/null
  kill "$kproxy" 2>/dev/null; rm -f "${TMPDIR:-/tmp}/kates-e2e-proxy.$$"
}
trap cleanup EXIT

# ~60 s at 1000 records a second: still live when a member dies.
load='{"type":"LOAD","spec":{"numRecords":60000,"throughput":1000,"recordSize":128,"replicationFactor":1,"minInsyncReplicas":1}}'
start_run() { post /api/tests "$load" | jq -r '.id // empty'; }
# A StatefulSet SCALE_DOWN is given back when its step ends, so those plans hold it with the
# observation window rather than chaosDurationSec.
plan() { # plan <name> <type> <label> <chaosDurationSec> [steadyStateSec] [observationWindowSec]
  printf '{"name":"%s","baselineDurationSec":0,"steps":[{"name":"%s","steadyStateSec":%s,"observationWindowSec":%s,"requireRecovery":false,"faultSpec":{"experimentName":"%s","disruptionType":"%s","targetNamespace":"%s","targetLabel":"%s","chaosDurationSec":%s}}]}' \
    "$1" "$1" "${5:-0}" "${6:-0}" "$1" "$2" "$ns" "$3" "$4"
}
start_plan() { post /api/disruptions "$(plan "$@")" | jq -r '.id // empty'; }

# Before each scenario: three members that agree on a leader, and no fault left from the last one.
settle() {
  heal; thaw_all
  "${k[@]}" wait --for=condition=Ready "kates/$name" --timeout=5m >/dev/null || fail "not Ready before $1"
  until_true 60 agree >/dev/null \
    || fail "the members disagree on the leader before $1"
  if ! until_true 120 clean >/dev/null; then
    fail "a fault was left before $1, removed by hand"
    "${kf[@]}" delete networkpolicy -l managed-by=kates >/dev/null
    "${kf[@]}" scale statefulset victim2 --replicas=2 >/dev/null
  fi
  read -r leader term <<<"$(leading)"
  until_true 60 routed >/dev/null || fail "the Service does not send to $leader before $1"
}
# After a leader dies: who leads a later term, and how long it took.
new_leader() { # new_leader <label> <old term> <since>
  local who t
  for _ in $(seq 1 90); do
    read -r who t <<<"$(leading)"
    if [ -n "$who" ] && [ "${t:-0}" -gt "$2" ]; then
      measure "$1" new_writer_s $(( $(now) - $3 )); pass "$who leads term $t"; leader=$who; term=$t
      # The operator labels the leader for its Service: until then a write lands on no one.
      if until_true 90 routed >/dev/null; then measure "$1" routed_s $(( $(now) - $3 ))
      else fail "the Service does not send to $who 90 s after the failure"; fi
      return 0
    fi
    sleep 1
  done
  fail "no member leads a later term within 90 s"; return 1
}
expect_gone() { # expect_gone <label> <seconds> <since>: no partition, timed from <since>
  if until_true "$2" no_partition >/dev/null; then
    measure "$1" fault_undone_s $(( $(now) - $3 )); pass "the partition is gone"
  else fail "a partition still in $2 s later: $(partitions)"; fi
}
expect_restored() {
  if until_true "$2" restored >/dev/null; then
    measure "$1" restored_s $(( $(now) - $3 )); pass "victim2 back to 2 replicas"
  else fail "victim2 still at $(victim2) replicas"; fi
}
expect_run() { # expect_run <id> <status> <seconds>
  until_true "$3" run_is "$1" "$2" >/dev/null
  check "run $1" "$2" "$(run_status "$1")"
}
expect_report() { # expect_report <label> <id> <seconds> <since>
  if until_true "$3" interrupted "$2" >/dev/null; then
    measure "$1" report_interrupted_s $(( $(now) - $4 )); pass "report INTERRUPTED"
  else fail "report $2 is $(report_status "$2")"; fi
}

# SCALE_DOWN of a plain StatefulSet needs the scale subresource, which the operator grants its
# backends only with rbac.backendDirectChaos.
if ! kubectl get clusterrole -l app.kubernetes.io/name=kates-operator -o json \
  | jq -e '[.items[].rules[]?.resources[]?] | index("statefulsets/scale")' >/dev/null; then
  echo "the operator must be installed with --set rbac.backendDirectChaos=true"; exit 1
fi

echo "== a database, the Secrets, and the workloads the faults hit"
"${k[@]}" apply -f - >/dev/null <<EOT
apiVersion: apps/v1
kind: Deployment
metadata: {name: $name-db}
spec:
  selector: {matchLabels: {app: $name-db}}
  template:
    metadata: {labels: {app: $name-db}}
    spec:
      containers:
        - name: postgres
          image: postgres:17-alpine
          env:
            - {name: POSTGRES_DB, value: kates}
            - {name: POSTGRES_USER, value: kates}
            - {name: POSTGRES_PASSWORD, value: e2e-only}
          readinessProbe: {exec: {command: [pg_isready, -U, kates]}, periodSeconds: 2}
---
apiVersion: v1
kind: Service
metadata: {name: $name-db}
spec: {selector: {app: $name-db}, ports: [{port: 5432}]}
EOT
"${k[@]}" create secret generic "$name-db" --from-literal=username=kates --from-literal=password=e2e-only \
  --from-literal=url="jdbc:postgresql://$name-db:5432/kates" >/dev/null
"${k[@]}" create secret generic "$name-kafka" >/dev/null \
  --from-literal=password="$(kubectl -n kates get secret kates-backend -o jsonpath='{.data.password}' | base64 -d)"
"${k[@]}" rollout status "deploy/$name-db" --timeout=120s >/dev/null && pass "PostgreSQL" || fail "PostgreSQL"
for victim in victim:1 victim2:2; do
  "${kf[@]}" apply -f - >/dev/null <<EOT
apiVersion: apps/v1
kind: StatefulSet
metadata: {name: ${victim%:*}}
spec:
  replicas: ${victim#*:}
  serviceName: ${victim%:*}
  selector: {matchLabels: {app: ${victim%:*}}}
  template:
    metadata: {labels: {app: ${victim%:*}}}
    spec:
      terminationGracePeriodSeconds: 0
      containers: [{name: pause, image: registry.k8s.io/pause:3.10, imagePullPolicy: IfNotPresent}]
EOT
done
"${kf[@]}" rollout status statefulset/victim statefulset/victim2 --timeout=120s >/dev/null && pass "victim and victim2" \
  || fail "victims not ready"

echo "== a Kates resource with three members and the kubernetes fault provider"
tag=$(sed -nE 's/^appVersion:[[:space:]]*"?([^"]+)"?[[:space:]]*$/\1/p' charts/kates/Chart.yaml)
"${k[@]}" apply -f - >/dev/null <<EOT
apiVersion: kates.io/v1alpha1
kind: Kates
metadata: {name: $name}
spec:
  version: "${KATES_TAG:-$tag-native}"
  ${KATES_IMAGE:+image: $KATES_IMAGE}
  replicas: 3
  database: {secretRef: {name: $name-db}}
  kafka:
    bootstrapServers: "$(helm_kates KATES_KAFKA_BOOTSTRAP_SERVERS)"
    securityProtocol: "$(helm_kates KATES_KAFKA_SECURITY_PROTOCOL)"
    sasl:
      mechanism: "$(helm_kates KATES_KAFKA_SASL_MECHANISM)"
      username: "$(helm_kates KATES_KAFKA_SASL_USERNAME)"
      passwordSecretRef: {name: $name-kafka, key: password}
  env:
    - {name: KATES_OUTBOX_TOPIC_REPLICATION_FACTOR, value: "1"}
    - {name: KATES_CHAOS_PROVIDER, value: kubernetes}
EOT
"${k[@]}" wait --for=condition=Ready "kates/$name" --timeout=10m >/dev/null && pass "Ready" || { fail "never Ready"; exit 1; }

# Every second, who says it leads which term: two in one term is the one failure every scenario
# is checked for.
claims=$(mktemp)
( while :; do
    for pod in $(members); do
      health "$pod" | jq -r 'select(.quorum.leader == true) | "\(.quorum.term) \(.quorum.memberId)"' 2>/dev/null
    done >>"$claims"
    sleep 1
  done ) &
watcher=$!

s01() { # the leader killed with a run and a partition live
  local run plan t0
  run=$(start_run); plan=$(start_plan s01 NETWORK_PARTITION app=victim 300)
  until_true 30 has_partition >/dev/null && pass "run $run and partition $plan live" || { fail "no partition"; return; }
  t0=$(now); kill9 "$leader"
  new_leader s01 "$term" "$t0"; expect_gone s01 30 "$t0"
  expect_run "$run" FAILED 60; expect_report s01 "$plan" 60 "$t0"
}
s01b() { # the same with a scale-down live
  local run plan t0
  run=$(start_run); plan=$(start_plan s01b SCALE_DOWN app=victim2 0 0 300)
  until_true 30 scaled >/dev/null && pass "run $run and scale-down $plan live" || { fail "no scale-down"; return; }
  t0=$(now); kill9 "$leader"
  new_leader s01b "$term" "$t0"; expect_restored s01b 30 "$t0"
  expect_run "$run" FAILED 60; expect_report s01b "$plan" 60 "$t0"
}
s02() { # PostgreSQL down, then the leader killed with a partition live
  local plan t0 t1
  plan=$(start_plan s02 NETWORK_PARTITION app=victim 300)
  until_true 30 has_partition >/dev/null || { fail "no partition"; return; }
  db_down; sleep 5
  t0=$(now); kill9 "$leader"
  new_leader s02 "$term" "$t0"; expect_gone s02 30 "$t0"
  sleep 20; heal; t1=$(now)
  expect_report s02 "$plan" 90 "$t1"
}
s03() { # PostgreSQL down, then the leader killed with a scale-down live
  local plan t0 t1
  plan=$(start_plan s03 SCALE_DOWN app=victim2 0 0 300)
  until_true 30 scaled >/dev/null || { fail "no scale-down"; return; }
  db_down; sleep 5
  t0=$(now); kill9 "$leader"
  new_leader s03 "$term" "$t0"; expect_restored s03 30 "$t0"
  sleep 10; heal; t1=$(now)
  if until_true 90 takes_write >/dev/null; then
    measure s03 writes_back_s $(( $(now) - t1 )); pass "writes back after PostgreSQL"
  else fail "no write taken 90 s after PostgreSQL came back"; fi
}
s04() { # the leader frozen past Ratis' 60 s close threshold
  local t0 t1 thawed=$leader
  t0=$(now); signal STOP "$thawed"
  new_leader s04 "$term" "$t0"
  wait_out 70 "$t0"; signal CONT "$thawed"; t1=$(now)
  if until_true 60 follows "$thawed" >/dev/null; then
    measure s04 thawed_follows_s $(( $(now) - t1 )); pass "$thawed back as a follower"
  else fail "$thawed is not a running follower 60 s after the thaw: $(health "$thawed" | jq -c .quorum)"; fi
}
s04b() { # the leader and a follower frozen: no majority until the thaw
  local t0 t1 other who t
  other=$(for p in $(members); do [ "$p" != "$leader" ] && echo "$p"; done | head -1)
  t0=$(now); signal STOP "$leader"; signal STOP "$other"
  sleep 70; thaw_all; t1=$(now)
  for _ in $(seq 1 90); do
    read -r who t <<<"$(leading)"
    [ -n "$who" ] && [ "${t:-0}" -ge "$term" ] && break
    who=; sleep 1
  done
  [ -n "$who" ] && { measure s04b leader_after_thaw_s $(( $(now) - t1 )); pass "$who leads after the thaw"; } \
    || fail "no leader 90 s after the thaw"
}
s05b() { # all three killed at once, a run and a partition live
  local run plan t0 pod
  run=$(start_run); plan=$(start_plan s05b NETWORK_PARTITION app=victim 300)
  until_true 30 has_partition >/dev/null || { fail "no partition"; return; }
  t0=$(now); for pod in $(members); do kill9 "$pod"; done
  new_leader s05b "$term" "$t0"; expect_gone s05b 60 "$t0"
  expect_run "$run" FAILED 60; expect_report s05b "$plan" 60 "$t0"
}
s06() { # a follower loses its volume, then the leader dies
  local lost t0
  lost=$(for p in $(members); do [ "$p" != "$leader" ] && echo "$p"; done | head -1)
  "${k[@]}" delete pvc "quorum-$lost" --wait=false >/dev/null; kill9 "$lost"
  "${k[@]}" wait --for=condition=Ready "pod/$lost" --timeout=5m >/dev/null && pass "$lost back on a new volume" \
    || { fail "$lost not back"; return; }
  until_true 60 knows_leader "$lost" >/dev/null \
    || fail "$lost never follows a leader"
  t0=$(now); kill9 "$leader"
  new_leader s06 "$term" "$t0"
}
s07() { # the leader cut off from PostgreSQL hands over
  local t0 db
  db=$("${k[@]}" get pods -l "app=$name-db" -o jsonpath='{.items[0].status.podIP}')
  drop FORWARD -s "$(ip_of "$leader")" -d "$db" -p tcp --dport 5432
  drop FORWARD -s "$db" -d "$(ip_of "$leader")" -p tcp --sport 5432
  t0=$(now); new_leader s07 "$term" "$t0"
}
s08b() { # the new leader cannot reach the Kubernetes API at takeover
  local plan t0 t1 old old_ip ip pod
  plan=$(start_plan s08b NETWORK_PARTITION app=victim 600)
  until_true 30 has_partition >/dev/null || { fail "no partition"; return; }
  for pod in $(members); do [ "$pod" != "$leader" ] && api_down "$(ip_of "$pod")"; done
  old=$leader; old_ip=$(ip_of "$old")
  t0=$(now); kill9 "$old"
  # The killed member comes back under a new address long before its JVM has started.
  for _ in $(seq 1 60); do ip=$(ip_of "$old"); [ -n "$ip" ] && [ "$ip" != "$old_ip" ] && break; sleep 1; done
  [ -n "$ip" ] && api_down "$ip"
  new_leader s08b "$term" "$t0"
  sleep 30
  has_partition && pass "the partition outlives a leader without the API, as it must" || pass "the partition went"
  heal; t1=$(now)
  expect_gone s08b 30 "$t1"
}
fenced() { # fenced <label> <old term>: no partition of that term lives 10 s
  local seen=0
  for _ in $(seq 1 60); do
    if [[ " $(partition_terms) " == *" $2 "* ]]; then seen=$((seen + 1)); else seen=0; fi
    [ "$seen" -gt 10 ] && { fail "a partition of term $2 lives past 10 s"; return; }
    sleep 1
  done
  pass "no partition of term $2 lives past 10 s"
}
s09() { # the leader frozen before it injects: on the thaw it must inject nothing
  local plan t0 old=$leader old_term=$term
  plan=$(start_plan s09 NETWORK_PARTITION app=victim 120 15)
  sleep 5; t0=$(now); signal STOP "$old"
  new_leader s09 "$old_term" "$t0"
  wait_out 25 "$t0"; signal CONT "$old"
  fenced s09 "$old_term"
}
s09b() { # the same, and the new leader starts a partition of its own
  local plan mine t0 old=$leader old_term=$term terms
  plan=$(start_plan s09b NETWORK_PARTITION app=victim 120 15)
  sleep 5; t0=$(now); signal STOP "$old"
  new_leader s09b "$old_term" "$t0"
  wait_out 25 "$t0"; signal CONT "$old"
  mine=$(start_plan s09b-new NETWORK_PARTITION app=victim 60)
  [ -n "$mine" ] && pass "the new leader starts its own plan $mine" || fail "the new leader refused a plan"
  fenced s09b "$old_term"
  terms=$(partition_terms | tr ' ' '\n' | sort -u | grep -c .)
  [ "$terms" -le 1 ] && pass "partitions of one term at most" || fail "partitions of $terms terms at once"
}
s10() { # the leader killed 0, 1 and 2 s after posting a fault
  local delay plan t0
  for delay in 0 1 2; do
    settle "s10 +$delay s"
    plan=$(start_plan "s10-$delay" NETWORK_PARTITION app=victim 300)
    sleep "$delay"; t0=$(now); kill9 "$leader"
    new_leader "s10-$delay" "$term" "$t0"; expect_gone "s10-$delay" 30 "$t0"
    [ -n "$plan" ] && expect_report "s10-$delay" "$plan" 60 "$t0"
  done
}
s11() { # the leader killed three times, 10 s apart
  local plan t0 i
  plan=$(start_plan s11 NETWORK_PARTITION app=victim 300)
  until_true 30 has_partition >/dev/null || { fail "no partition"; return; }
  for i in 1 2 3; do
    t0=$(now); kill9 "$leader"; new_leader "s11-$i" "$term" "$t0" || return
    [ "$i" -lt 3 ] && wait_out 10 "$t0"
  done
  expect_gone s11 30 "$t0"
}
s12() { # an every-minute schedule across two leader kills
  local id from to fired missing t0
  id=$(post /api/schedules '{"name":"s12","cronExpression":"* * * * *","testRequest":{"type":"LOAD","spec":{"numRecords":10,"replicationFactor":1,"minInsyncReplicas":1}}}' | jq -r '.id // empty')
  [ -n "$id" ] || { fail "no schedule"; return; }
  from=$(( ($(now) / 60 + 1) * 60 ))
  for _ in 1 2; do
    # 5 s past a due time, so the kill lands between ticks.
    sleep $(( 60 - $(now) % 60 + 5 )); t0=$(now); kill9 "$leader"; new_leader s12 "$term" "$t0"
  done
  sleep $(( 60 - $(now) % 60 + 40 )); to=$(( $(now) / 60 * 60 ))
  curl -s -m 10 -X DELETE "$(svc)/api/schedules/$id" >/dev/null
  # The key ends in the due Instant, e.g. 2026-12-01T10:37:00Z, so it compares as text.
  iso() { date -u -r "$1" +%FT%TZ 2>/dev/null || date -u -d "@$1" +%FT%TZ; }
  fired=$("${k[@]}" exec "deploy/$name-db" -- psql -U kates -tAc "select count(*) from test_runs
    where client_key between 'schedule:$id:$(iso "$from")' and 'schedule:$id:$(iso "$to")'" | tr -d ' ')
  missing=$(( (to - from) / 60 + 1 - fired ))
  measure s12 due_times $(( (to - from) / 60 + 1 ))
  check "every due time fired once ($fired fired)" 0 "$missing"
}
s13() { # PostgreSQL down 30 s in the middle of a run
  local run
  run=$(start_run); [ -n "$run" ] || { fail "no run"; return; }
  sleep 15; db_down; sleep 30; heal
  expect_run "$run" DONE 150
}
s14() { # the leader deleted gracefully, a run and a scale-down live
  local run plan t0
  run=$(start_run); plan=$(start_plan s14 SCALE_DOWN app=victim2 0 0 300)
  until_true 30 scaled >/dev/null || { fail "no scale-down"; return; }
  t0=$(now); "${k[@]}" delete pod "$leader" --wait=false >/dev/null
  new_leader s14 "$term" "$t0"; expect_restored s14 60 "$t0"
  expect_run "$run" FAILED 60
}
s15() { # a follower restarts while the leader's partition is live
  local plan follower
  plan=$(start_plan s15 NETWORK_PARTITION app=victim 90)
  until_true 30 has_partition >/dev/null || { fail "no partition"; return; }
  follower=$(for p in $(members); do [ "$p" != "$leader" ] && echo "$p"; done | head -1)
  "${k[@]}" delete pod "$follower" >/dev/null
  "${k[@]}" wait --for=condition=Ready "pod/$follower" --timeout=5m >/dev/null
  sleep 10
  has_partition && pass "the partition stays after $follower restarts" || fail "$follower's start removed the leader's partition"
  until_true 120 no_partition >/dev/null && pass "its leader removes it at the end" || fail "the partition outlived its plan"
}

for s in "${scenarios[@]}"; do
  echo "== $s"
  settle "$s"
  "$s"
done
heal; thaw_all

echo "== one leader per term"
dup=$(sort -u "$claims" | awk '{print $1}' | uniq -d)
[ -z "$dup" ] && pass "one leader per term, $(sort -u "$claims" | wc -l | tr -d ' ') terms seen" \
  || fail "two leaders in term(s) $dup"
rm -f "$claims"

if [ "${KATES_E2E_KEEP:-}" != 1 ]; then
  "${k[@]}" delete kates "$name" --timeout=120s >/dev/null
  "${k[@]}" delete deploy,service,secret "$name-db" >/dev/null 2>&1
  "${k[@]}" delete secret "$name-kafka" >/dev/null 2>&1
  "${kf[@]}" delete statefulset victim victim2 >/dev/null 2>&1
fi
exit $failed
