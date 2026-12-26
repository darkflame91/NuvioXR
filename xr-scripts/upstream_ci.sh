#!/usr/bin/env bash
# Steps shared by .github/workflows/xr-ci.yml and xr-upstream-release.yml. Meant for a GitHub-hosted Ubuntu runner.
#   runner           free disk space, add swap, install the NDK and CMake versions the build pins
#   checkout COMMIT  switch to the merged commit from merged.bundle (artifact of the prepare job)
#   properties       write local.properties from $LOCAL_PROPERTIES_BASE64 (may be empty), without any signing entries
#   throwaway-key    make a signing key for a build that needs one but is not released (goes to $GITHUB_ENV)
#   stop             stop the Gradle and Kotlin daemons, so that one phase's memory is free for the next
#   sign IN OUT      sign an APK with the key in $KEYSTORE_BASE64, $KEY_ALIAS, $STORE_PASSWORD, $KEY_PASSWORD
set -euo pipefail

case "${1:-}" in
  runner)
    # Refuses to run anywhere but on CI: it deletes system folders.
    [[ "${GITHUB_ACTIONS:-}" == "true" && "${RUNNER_OS:-}" == "Linux" ]] || { echo "Only for a GitHub Linux runner" >&2; exit 1; }
    sudo rm -rf /usr/share/dotnet /usr/local/.ghcup /opt/ghc /usr/local/share/boost /opt/hostedtoolcache/CodeQL
    # 16 GB of RAM is less than the Gradle daemon (6 GB), the Kotlin daemon (8 GB) and the test JVM together.
    sudo fallocate -l 12G /xr-swap
    sudo chmod 600 /xr-swap
    sudo mkswap /xr-swap
    sudo swapon /xr-swap
    yes 2>/dev/null | "${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager" --install "ndk;29.0.14206865" "cmake;3.22.1" > /dev/null || true
    [[ -d "${ANDROID_HOME}/ndk/29.0.14206865" ]] || { echo "NDK 29.0.14206865 was not installed" >&2; exit 1; }
    df -h / && free -h
    ;;
  checkout)
    commit="${2:?commit}"
    [[ "${commit}" =~ ^[0-9a-f]{40}$ ]] || { echo "Not a commit ID: ${commit}" >&2; exit 1; }
    git fetch --no-tags merged/merged.bundle refs/heads/xr-merged
    [[ "$(git rev-parse FETCH_HEAD)" == "${commit}" ]] || { echo "The bundle holds another commit" >&2; exit 1; }
    git checkout --quiet --detach "${commit}"
    git log -1 --format='%H %s'
    ;;
  properties)
    printf '%s' "${LOCAL_PROPERTIES_BASE64:-}" | base64 --decode \
      | sed -E '/^[[:space:]]*(sdk\.dir|NUVIO_RELEASE_[A-Z_]+|SENTRY_AUTH_TOKEN)[[:space:]]*=/d' > local.properties
    ;;
  throwaway-key)
    key="${RUNNER_TEMP:?}/throwaway.jks"
    keytool -genkeypair -keystore "${key}" -storepass android -alias throwaway -keypass android \
      -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000 2> /dev/null
    {
      echo "NUVIO_RELEASE_STORE_FILE=${key}"
      echo "NUVIO_RELEASE_KEY_ALIAS=throwaway"
      echo "NUVIO_RELEASE_KEY_PASSWORD=android"
      echo "NUVIO_RELEASE_STORE_PASSWORD=android"
    } >> "${GITHUB_ENV:?}"
    ;;
  stop)
    ./gradlew --stop > /dev/null
    pkill -f KotlinCompileDaemon || true
    ;;
  sign)
    in="${2:?input APK}" out="${3:?output APK}"
    for name in KEYSTORE_BASE64 KEY_ALIAS STORE_PASSWORD KEY_PASSWORD; do
      [[ -n "${!name:-}" ]] || { echo "Missing secret for ${name}" >&2; exit 1; }
    done
    keystore="$(mktemp)"
    trap 'rm -f "${keystore}"' EXIT
    printf '%s' "${KEYSTORE_BASE64}" | base64 --decode > "${keystore}"
    tools="$(find "${ANDROID_HOME}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
    "${tools}/apksigner" sign --ks "${keystore}" --ks-key-alias "${KEY_ALIAS}" --ks-pass env:STORE_PASSWORD \
      --key-pass env:KEY_PASSWORD --out "${out}" "${in}"
    certificate="$("${tools}/apksigner" verify --print-certs "${out}" | sed -n 's/^.*certificate SHA-256 digest: //p' | head -n 1)"
    echo "Signed with certificate SHA-256 ${certificate}"
    if [[ -n "${EXPECTED_CERT_SHA256:-}" && "${certificate}" != "${EXPECTED_CERT_SHA256}" ]]; then
      echo "Not the certificate in XR_CERT_SHA256: installed apps could not update to this APK" >&2
      exit 1
    fi
    ;;
  *)
    sed -n '2,9p' "$0" >&2
    exit 1
    ;;
esac
