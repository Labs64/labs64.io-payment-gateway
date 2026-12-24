#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
backend_dir=$(cd -- "$script_dir/.." && pwd)
ci_compose="$backend_dir/../.github/compose/payment-gateway-deps.yml"
test_compose="$script_dir/compose.test-postgres.yml"
published_compose="$script_dir/compose.test-postgres-published.yml"
project="pg-it-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"

export PAYMENT_GATEWAY_PG_TEST_IMAGE
PAYMENT_GATEWAY_PG_TEST_IMAGE=$(docker compose -f "$ci_compose" config --images postgres)
export PAYMENT_GATEWAY_PG_TEST_USER=payment_gateway_test
export PAYMENT_GATEWAY_PG_TEST_DATABASE=payment_gateway_test
export PAYMENT_GATEWAY_PG_TEST_PASSWORD
PAYMENT_GATEWAY_PG_TEST_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')

test_host=${PAYMENT_GATEWAY_PG_IT_HOST:-}
default_bind_address=""
devcontainer_id=""
use_network=false
network_connected=false
if [[ -z "$test_host" && -f /.dockerenv ]]; then
    if ! devcontainer_id=$(docker inspect --format '{{.Id}}' "${HOSTNAME:-$(hostname)}" 2>/dev/null); then
        echo "Cannot identify this devcontainer in the Docker daemon. Set PAYMENT_GATEWAY_PG_IT_HOST and PAYMENT_GATEWAY_PG_IT_BIND_ADDRESS for your Docker setup." >&2
        exit 1
    fi
    network_mode=$(docker inspect --format '{{.HostConfig.NetworkMode}}' "$devcontainer_id")
    docker_platform=$(docker info --format '{{.OperatingSystem}}')
    case "$network_mode" in
        host) devcontainer_id=""; test_host=127.0.0.1 ;;
        *)
            if [[ "$docker_platform" == *"Docker Desktop"* ]]; then
                # Docker Desktop exposes host-published loopback ports through this hostname.
                devcontainer_id=""
                test_host=host.docker.internal
                default_bind_address=127.0.0.1
            elif [[ "$network_mode" == container:* ]]; then
                echo "A shared container network requires explicit PAYMENT_GATEWAY_PG_IT_HOST and PAYMENT_GATEWAY_PG_IT_BIND_ADDRESS." >&2
                exit 1
            else
                use_network=true
            fi
            ;;
    esac
fi

compose=(docker compose --project-name "$project" -f "$test_compose")
if [[ "$use_network" != true ]]; then
    test_host=${test_host:-127.0.0.1}
    bind_address=${PAYMENT_GATEWAY_PG_IT_BIND_ADDRESS:-${default_bind_address:-$test_host}}
    if [[ "$bind_address" == "localhost" ]]; then
        bind_address=127.0.0.1
    elif [[ "$bind_address" != *.* || "$bind_address" == *[!0-9.]* ]]; then
        bind_address=$(getent ahostsv4 "$bind_address" | awk 'NR == 1 {print $1}')
    fi
    if [[ -z "$bind_address" ]]; then
        echo "Cannot determine the PostgreSQL test bind address." >&2
        exit 1
    fi
    export PAYMENT_GATEWAY_PG_TEST_BIND_ADDRESS="$bind_address"
    compose+=(-f "$published_compose")
fi

cleanup() {
    local result=$?
    local connected_containers=""
    if [[ -n "$devcontainer_id" && "$use_network" == true ]]; then
        if connected_containers=$(docker network inspect "${project}_default" \
                --format '{{range $id, $_ := .Containers}}{{println $id}}{{end}}' 2>/dev/null); then
            if [[ "$connected_containers" == *"$devcontainer_id"* ]] \
                    && ! docker network disconnect "${project}_default" "$devcontainer_id" >/dev/null 2>&1; then
                echo "Failed to disconnect the devcontainer from PostgreSQL test network ${project}_default." >&2
                if [[ "$result" -eq 0 ]]; then result=1; fi
            fi
        elif [[ "$network_connected" == true ]]; then
            echo "Cannot inspect PostgreSQL test network ${project}_default during cleanup." >&2
            if [[ "$result" -eq 0 ]]; then result=1; fi
        fi
    fi
    if ! "${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1; then
        echo "Failed to remove PostgreSQL test resources for project $project." >&2
        if [[ "$result" -eq 0 ]]; then result=1; fi
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"${compose[@]}" up --detach --wait --wait-timeout 75
if [[ "$use_network" == true ]]; then
    docker network connect "${project}_default" "$devcontainer_id"
    network_connected=true
    postgres_id=$("${compose[@]}" ps --quiet postgres)
    test_host=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$postgres_id")
    if [[ -z "$test_host" ]]; then
        echo "Cannot determine the PostgreSQL test container address." >&2
        exit 1
    fi
    published_port=5432
else
    published_port=$("${compose[@]}" port postgres 5432)
    published_port=${published_port##*:}
fi

# Fail before starting Maven if the dev container cannot reach the test database.
if command -v timeout >/dev/null 2>&1; then
    if ! timeout 5 bash -c 'exec 3<>"/dev/tcp/$1/$2"' _ "$test_host" "$published_port" 2>/dev/null; then
        echo "Cannot reach temporary PostgreSQL at $test_host:$published_port from the test environment." >&2
        echo "Check Docker networking or configure PAYMENT_GATEWAY_PG_IT_HOST and PAYMENT_GATEWAY_PG_IT_BIND_ADDRESS." >&2
        exit 1
    fi
fi
export PAYMENT_GATEWAY_PG_IT_URL="jdbc:postgresql://$test_host:$published_port/$PAYMENT_GATEWAY_PG_TEST_DATABASE"
export PAYMENT_GATEWAY_PG_IT_USER="$PAYMENT_GATEWAY_PG_TEST_USER"
export PAYMENT_GATEWAY_PG_IT_PASSWORD="$PAYMENT_GATEWAY_PG_TEST_PASSWORD"

cd "$backend_dir"
mvn -f ../pom.xml -pl payment-gateway-be -am clean verify
