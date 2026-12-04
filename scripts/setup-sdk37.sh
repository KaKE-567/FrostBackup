#!/usr/bin/env bash
# REMOVED - do not use.
#
# This script used to fake an API 37 (Android 17) platform by copying whatever the
# newest installed platform was into $ANDROID_HOME/platforms/android-37 and rewriting
# source.properties, package.xml and build.prop to claim ApiLevel=37.
#
# That produced a build compiled against API 36 stubs while declaring targetSdk 37:
#
#   - no API 37 API was actually callable
#   - the platform applied 37 behaviour changes to code never compiled or tested
#     against them
#   - Lint's NewApi check trusted the declared compileSdk and stopped warning
#
# CI now installs a real platform-36 via sdkmanager. If API 37 is ever needed, install
# the genuine platform the same way. Never fake it.

set -e
echo "setup-sdk37.sh has been removed." >&2
echo "" >&2
echo "It faked an API 37 platform by copying android-36 and rewriting its metadata." >&2
echo "CI installs a real platform-36 via sdkmanager instead." >&2
exit 1
