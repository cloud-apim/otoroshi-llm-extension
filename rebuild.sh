#!/bin/sh
# studio fronts + fat jar, then restarts the dev otoroshi: see the rebuild task of mise.toml
exec mise run rebuild "$@"
