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
  | docker run --rm -i "$image")
printf '%s\n' "$output"

grep -Fq 'Короткая ссылка: https://go.example/' <<< "$output"
grep -Eq 'https://go\.example/[A-Za-z0-9]+ \| 0/2 \| .*https://example\.com/docker-smoke' <<< "$output"
grep -Eq 'UUID: [0-9a-f-]{36}' <<< "$output"
grep -Fq 'До свидания.' <<< "$output"
if grep -Fq 'Ошибка' <<< "$output"; then
  printf '%s\n' 'Container smoke check failed: CLI reported an error.' >&2
  exit 1
fi
printf '%s\n' 'Container smoke check: PASS'
