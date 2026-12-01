#!/usr/bin/env bash
# Prints the test suites of a group as `sbt testOnly` takes them (`*.NameSuite ...`), for the test tasks of mise.toml.
#
#   scripts/test-suites.sh offline|docker|online|all
#
# online   the suites that call a real provider (an api key in a `*_TOKEN` variable, GEMINI_API_KEY), download a model
#          (jlama) or need an ollama on localhost:11434 (models phi3, phi4, llama3.2, gemma4), node and the MCP test
#          servers. Mostly never run: there is no infra to run them all the time.
# docker   the suites that start a PostgreSQL with testcontainers. munit ignores them when docker is not there.
# offline  every other suite: fake upstream servers only, no key, no model, no docker. A new suite is offline unless it
#          is listed here.
#
# The names are matched with `*.` in front: testOnly only understands `*` as a wildcard.

set -euo pipefail

cd "$(dirname "$0")/.."

ONLINE=(
  # api keys of real providers (src/test/scala/.../providers.scala, LlmProviders)
  ProvidersSuite ImageContentSuite DocumentCitationSuite ReasoningSuite OvhModelsSuite StreamingWithAuditingSuite
  MistralSuite GeminiOpenaiSuite
  # one of its tests calls openai with OPENAI_TOKEN
  ProviderContextSuite
  # downloads a model from hugging face
  JlamaSuite
  # a real ollama on localhost:11434
  PromptInjectionGuardrailSuite ProviderModelsSuite ProviderModelsOverrideSuite
  # a real ollama, node at NODE_EXEC and the MCP test servers
  McpSuite
)

DOCKER=(
  AnalyticsProjectionsSuite AnalyticsQueriesSuite McpAuditSealsSuite
)

# the suites live in the suites/ directories, the base classes they extend (utils.scala) have no test of their own
all_suites() {
  find src/test/scala -path '*/suites/*' -name '*.scala' -exec grep -hoE '^(class|object) [A-Za-z0-9_]+Suite extends' {} + |
    awk '{print $2}' | sort -u
}

in_list() {
  local name="$1"; shift
  local item
  for item in "$@"; do [[ "$item" == "$name" ]] && return 0; done
  return 1
}

group="${1:-}"
suites=()
case "$group" in
  online) suites=("${ONLINE[@]}") ;;
  docker) suites=("${DOCKER[@]}") ;;
  offline)
    while read -r suite; do
      in_list "$suite" "${ONLINE[@]}" "${DOCKER[@]}" || suites+=("$suite")
    done < <(all_suites)
    ;;
  all) while read -r suite; do suites+=("$suite"); done < <(all_suites) ;;
  *)
    echo "usage: $0 offline|docker|online|all" >&2
    exit 2
    ;;
esac

# a suite listed here that no longer exists would silently match nothing
known="$(all_suites)"
for suite in "${suites[@]}"; do
  grep -qx "$suite" <<< "$known" || { echo "unknown suite: $suite (scripts/test-suites.sh)" >&2; exit 1; }
done

printf '*.%s ' "${suites[@]}"
echo
