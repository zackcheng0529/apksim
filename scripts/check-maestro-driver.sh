#!/bin/bash
# Checks that apksim adapts the server of each Maestro driver it knows (dev.apksim.MaestroDriverCheck): the driver of
# Maestro 2.2 to 2.13 names a port, 2.14's an address with it, which ended the instance with "Unsupported Maestro
# driver". No Maestro is needed. Exits 1 if any check fails. Needs work/apksim.jar (scripts/build.sh).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"
exec "$JDK/bin/java" -cp "$ROOT/work/apksim.jar:$ROOT/work/runtime/lib/*" dev.apksim.MaestroDriverCheck
