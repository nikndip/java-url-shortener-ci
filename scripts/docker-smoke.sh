#!/usr/bin/env bash
set -euo pipefail

image=${1:?Usage: bash scripts/docker-smoke.sh IMAGE}

docker run --rm --entrypoint sh "$image" -ec '
  test "$(id -u)" -ne 0
  test -f /app/java-url-shortener.jar
  test -f /app/shortener.properties
  test ! -d /app/src
  test ! -f /app/pom.xml
  test ! -d /usr/share/maven
  if command -v mvn >/dev/null 2>&1; then
    echo "Unexpected Maven in runtime" >&2
    exit 1
  fi
  if command -v javac >/dev/null 2>&1; then
    echo "Unexpected javac in runtime" >&2
    exit 1
  fi
  java -version
'
printf '%s\n' 'Runtime check: non-root, JRE, no Maven/javac/application sources.'

output=$(printf 'shorten https://example.com/docker-smoke 2\nlist\nwhoami\nexit\n' \
  | docker run --rm -i "$image" --cli)
printf '%s\n' "$output"

grep -Fq 'Короткая ссылка: https://go.example/' <<< "$output"
grep -Eq 'https://go\.example/[A-Za-z0-9]+ \| 0/2 \| .*https://example\.com/docker-smoke' <<< "$output"
grep -Eq 'UUID: [0-9a-f-]{36}' <<< "$output"
grep -Fq 'До свидания.' <<< "$output"
if grep -Fq 'Ошибка' <<< "$output"; then
  printf '%s\n' 'Container smoke check failed: CLI reported an error.' >&2
  exit 1
fi
printf '%s\n' 'Container CLI smoke check: PASS'

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
container="shortener-smoke-$$-${RANDOM}"
volume="${container}-data"
state=$(mktemp)
cleanup() {
  docker rm -f "$container" >/dev/null 2>&1 || true
  docker volume rm "$volume" >/dev/null 2>&1 || true
  rm -f -- "$state"
}
trap cleanup EXIT

docker volume create "$volume" >/dev/null
docker run -d --name "$container" \
  --mount "type=volume,source=$volume,target=/app/data" \
  -p 127.0.0.1::8080 "$image" >/dev/null
endpoint="http://$(docker port "$container" 8080/tcp)"
python3 "$script_dir/http-e2e.py" prepare "$endpoint" "$state"
docker restart "$container" >/dev/null
endpoint="http://$(docker port "$container" 8080/tcp)"
python3 "$script_dir/http-e2e.py" verify "$endpoint" "$state"
printf '%s\n' 'Container HTTP smoke check: PASS (health, create, redirects, quota, restart persistence).'
