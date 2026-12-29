#!/usr/bin/env bash
# Steps shared by .github/workflows/xr-ci.yml and xr-upstream-release.yml. Meant for a GitHub-hosted Ubuntu runner.
#   runner           free disk space, add swap, install the NDK and CMake versions the build pins
#   fetch COMMIT     get the merged commit from merged.bundle (artifact of the prepare job), without switching to it
#   checkout COMMIT  get it and switch to it
#   properties       write local.properties from $LOCAL_PROPERTIES_BASE64 (may be empty), without any signing entries
#   throwaway-key    make a signing key for a build that needs one but is not released (goes to $GITHUB_ENV)
#   stop             stop the Gradle and Kotlin daemons, so that one phase's memory is free for the next
#   sign IN OUT      sign an APK with the key in $KEYSTORE_BASE64, $KEY_ALIAS, $STORE_PASSWORD, $KEY_PASSWORD
#   publish APK NOTES  make the release $VERSION of $COMMIT, or only a draft if $DRAFT is true
set -euo pipefail

# These two refuse to run anywhere but on CI: "runner" deletes system folders, "properties" replaces local.properties.
if [[ "${1:-}" == "runner" || "${1:-}" == "properties" ]]; then
  [[ "${GITHUB_ACTIONS:-}" == "true" && "${RUNNER_OS:-}" == "Linux" ]] || { echo "Only for a GitHub Linux runner" >&2; exit 1; }
fi

case "${1:-}" in
  runner)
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
  fetch|checkout)
    commit="${2:?commit}"
    [[ "${commit}" =~ ^[0-9a-f]{40}$ ]] || { echo "Not a commit ID: ${commit}" >&2; exit 1; }
    git fetch --no-tags merged/merged.bundle refs/heads/xr-merged
    [[ "$(git rev-parse FETCH_HEAD)" == "${commit}" ]] || { echo "The bundle holds another commit" >&2; exit 1; }
    if [[ "$1" == "checkout" ]]; then git checkout --quiet --detach "${commit}"; fi
    git log -1 --format='%H %s' "${commit}"
    ;;
  properties)
    printf '%s' "${LOCAL_PROPERTIES_BASE64:-}" | base64 --decode \
      | sed -E '/^[[:space:]]*(sdk\.dir|NUVIO_RELEASE_[A-Z_]+|SENTRY_AUTH_TOKEN|SENTRY_DSN)[[:space:]]*=/d' > local.properties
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
    # The certificate of nuviotv.jks (public, it is in every APK).
    if [[ "${certificate}" != "9207acfd4e158807e043f2811396f883353415a2ff6bb2ae5e79d3170c4e5c1e" ]]; then
      echo "Not our certificate: installed apps could not update to this APK" >&2
      exit 1
    fi
    ;;
  publish)
    # The app never sees a release without its APK, and a run that dies anywhere is repaired by the next one:
    #   1. draft with the APK     only we see it          dies after it: the next run deletes the draft and starts again
    #   2. push tag and xr        both or neither         dies after it: "find" builds a plain tag without a release again
    #   3. draft -> published     one call
    # A draft for the maintainer gets an annotated tag instead, which "find" leaves alone, and xr stays (see the job promote).
    apk="${2:?APK}" notes="${3:?notes}"
    : "${VERSION:?}" "${COMMIT:?}" "${BASE:?}" "${GH_REPO:?}"
    flags=() latest=(--latest)
    if [[ "${PRERELEASE:?}" == "true" ]]; then flags=(--prerelease) latest=(); fi

    # "<draft: true or false> <ID>" for each release with our version.
    releases() {
      gh api --paginate "repos/${GH_REPO}/releases?per_page=100" \
        | jq -r '.[] | select(.tag_name == env.VERSION) | "\(.draft) \(.id)"'
    }
    drop_drafts() {
      local list id
      list="$(releases)" || return 1
      for id in $(sed -n 's/^true //p' <<< "${list}"); do gh api -X DELETE "repos/${GH_REPO}/releases/${id}"; done
    }

    found="$(releases)"
    if grep -q '^false' <<< "${found}"; then echo "::error::${VERSION} is published already"; exit 1; fi
    drop_drafts
    remote="$(git ls-remote origin refs/heads/xr "refs/tags/${VERSION}")"
    xr="$(awk '$2 == "refs/heads/xr" { print $1 }' <<< "${remote}")"
    tag="$(awk '$2 ~ "^refs/tags/" { print $1 }' <<< "${remote}")"
    if [[ "${xr}" != "${BASE}" && "${xr}" != "${COMMIT}" ]]; then
      echo "::error::xr got new commits during this run (${BASE} -> ${xr}). Nothing is published; the next run includes them."
      exit 1
    fi

    trap 'drop_drafts || true' EXIT
    gh release create "${VERSION}" --draft ${flags[@]+"${flags[@]}"} --title "NuvioXR ${VERSION}" --notes-file "${notes}" "${apk}"
    # Left by an interrupted run, never published (checked above).
    if [[ -n "${tag}" && ( "${tag}" != "${COMMIT}" || "${DRAFT:-}" == "true" ) ]]; then
      git push origin ":refs/tags/${VERSION}"
    fi
    if [[ "${DRAFT:-}" == "true" ]]; then
      git -c user.name="github-actions[bot]" -c user.email="41898282+github-actions[bot]@users.noreply.github.com" \
        tag --annotate --force --message "Draft, waits to be published by hand" "${VERSION}" "${COMMIT}"
      git push origin "refs/tags/${VERSION}"
      trap - EXIT
      exit 0
    fi
    git push --atomic origin "${COMMIT}:refs/tags/${VERSION}" "${COMMIT}:refs/heads/xr"
    trap - EXIT

    for wait in 10 30 60 0; do
      if gh release edit "${VERSION}" --draft=false --verify-tag ${latest[@]+"${latest[@]}"}; then exit 0; fi
      # The answer can get lost after GitHub has done it.
      if releases | grep -q '^false'; then exit 0; fi
      sleep "${wait}"
    done
    echo "::error::${VERSION} is ready as a draft, but GitHub did not publish it. The next daily run builds it again."
    exit 1
    ;;
  *)
    sed -n '2,11p' "$0" >&2
    exit 1
    ;;
esac
