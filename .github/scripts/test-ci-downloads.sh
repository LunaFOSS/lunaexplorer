#!/usr/bin/env bash
# Exercise download and retry behavior without network access or a Gradle build.
set -euo pipefail
trap 'echo "CI script test failed at line $LINENO" >&2' ERR
scripts=$(realpath "$(dirname "$0")")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

# Supply a tiny runtime with a known digest. Simulate a rate limit followed by
# a successful download, and a corrupt cache followed by an invalid response.
cp "$scripts/prepare-robolectric.sh" .
jar=android-all-instrumented-example.jar
item=org/robolectric/android-all-instrumented/example/$jar
echo "$(printf 'good' | sha256sum | cut -d ' ' -f 1)  $item" > robolectric.sha256
sleep() { echo "$1" >> waits; }
curl() {
    local dest=${@: -2:1} url=${!#}
    echo "$url" >> fetches
    if [[ $url == https://maven-central.storage-download.googleapis.com/* ]]; then
        return 22
    fi
    printf '%s' "$payload" > "$dest"
}
export -f curl sleep
export payload=good
bash prepare-robolectric.sh cache > output 2>&1
[[ $(cat "cache/sdk/$jar") == good && $(cat waits) == 5 ]]
mapfile -t urls < fetches
[[ ${urls[0]} == "https://maven-central.storage-download.googleapis.com/maven2/$item" ]]
[[ ${urls[1]} == "https://repo.maven.apache.org/maven2/$item" ]]
bash prepare-robolectric.sh cache > output 2>&1
[[ $(wc -l < fetches) == 2 ]]
echo corrupt > "cache/maven/$item"
: > waits
if payload=bad bash prepare-robolectric.sh cache > output 2>&1; then
    echo 'Accepted an invalid runtime' >&2
    exit 1
fi
[[ $(cat "cache/maven/$item") == corrupt && $(cat waits) == $'5\n20' ]]
bash prepare-robolectric.sh cache > output 2>&1
[[ $(cat "cache/sdk/$jar") == good ]]

cat > gradlew <<'GRADLE'
#!/usr/bin/env bash
[[ ${@: -2:1} == :check && ${!#} == '-Pexample=two words' ]] || exit 43
echo "$LUNA_MAVEN_MIRROR" >> attempts
if [[ $result == transient && $LUNA_MAVEN_MIRROR == false ]]; then exit 0; fi
echo 'Unrelated output containing HTTP status code 429'
echo '* What went wrong:'
case "$result" in
    transient) echo 'Could not GET artifact. Received status code 429 from server' ;;
    plugin) echo 'Plugin Repositories (could not resolve plugin artifact)' ;;
    test) echo 'There were failing tests.' ;;
    missing) echo 'Could not GET artifact. Received status code 404 from server' ;;
esac
echo '* Try:'
exit 42
GRADLE
chmod +x gradlew
: > waits
result=transient bash "$scripts/ci-gradle.sh" :check '-Pexample=two words' > output 2>&1
[[ $(cat attempts) == $'true\nfalse' && $(cat waits) == 10 ]]
for result in plugin test missing; do
    : > attempts
    : > waits
    status=0
    result=$result bash "$scripts/ci-gradle.sh" :check '-Pexample=two words' > output 2>&1 || status=$?
    [[ $status == 42 ]]
    if [[ $result == plugin ]]; then
        [[ $(cat attempts) == $'true\nfalse\ntrue' && $(cat waits) == $'10\n30' ]]
    else
        [[ $(cat attempts) == true && ! -s waits ]]
    fi
done
echo 'CI download and retry tests passed.'
