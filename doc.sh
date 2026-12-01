#!/bin/sh
# the documentation website is built and published to github pages by .github/workflows/docs.yaml,
# on every push to main touching documentation/. this rebuilds and republishes it without a push.
# see the doc:* tasks of mise.toml
exec mise run doc:publish "$@"
