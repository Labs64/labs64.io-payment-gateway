#!/usr/bin/env bash
set -euo pipefail
module_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd)"
container="payment-gateway-idempotency-test-$$"
docker run -d --rm --name "$container" redis:7-alpine >/dev/null
trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT
for script in start-or-replay begin-execution complete release; do
    docker cp "$module_dir/src/main/resources/redis/idempotency/$script.lua" "$container:/tmp/$script.lua"
done
run() { docker exec "$container" redis-cli --raw --eval "/tmp/$1.lua" payment-test , "${@:2}"; }
assert_eq() { if [[ "$1" != "$2" ]]; then printf 'Expected %s, got %s\n' "$2" "$1" >&2; exit 1; fi; }
assert_eq "$(run start-or-replay hash owner 30000 5000)" STARTED
assert_eq "$(run start-or-replay other different 30000 5000)" CONFLICT
assert_eq "$(run start-or-replay hash other 30000 5000)" PROCESSING
docker exec "$container" redis-cli HSET payment-test startedAt 0 >/dev/null
assert_eq "$(run start-or-replay corrected other 30000 5000)" STARTED
assert_eq "$(run begin-execution hash owner)" 0
assert_eq "$(run begin-execution corrected other)" 1
docker exec "$container" redis-cli HSET payment-test startedAt 0 >/dev/null
assert_eq "$(run start-or-replay corrected third 30000 5000)" OUTCOME_UNKNOWN
assert_eq "$(run release hash owner)" 0
assert_eq "$(run release corrected other)" 0
# A late definitive response from the same execution may still be saved.
assert_eq "$(run complete corrected other 500 '{}' '{"error":true}' 30000)" COMPLETED
result="$(run start-or-replay corrected third 30000 5000)"
assert_eq "$result" $'COMPLETED\n500\n{}\n{"error":true}'
assert_eq "$(run release corrected other)" 0
docker exec "$container" redis-cli DEL payment-test >/dev/null
assert_eq "$(run start-or-replay hash new 30000 5000)" STARTED
assert_eq "$(run release hash new)" 1
assert_eq "$(run start-or-replay hash legacy 30000 5000)" STARTED
docker exec "$container" redis-cli HSET payment-test status PROCESSING startedAt 0 >/dev/null
assert_eq "$(run start-or-replay hash another 30000 5000)" OUTCOME_UNKNOWN
docker exec "$container" redis-cli PEXPIRE payment-test 1 >/dev/null
assert_eq "$(run start-or-replay hash expired 30000 5000)" STARTED
printf 'Redis state, takeover, stale ownership, unknown outcome, 500 replay, loss, legacy and expiry checks passed.\n'
