#!/bin/sh
# Runs only the suites that do not need a real LLM provider (no API keys, no model, no docker).
# The groups of suites are in scripts/test-suites.sh, see the test:* tasks of mise.toml.
exec mise run test:offline "$@"
