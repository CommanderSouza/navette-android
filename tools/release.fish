#!/usr/bin/env fish
# Publishes the version in app/build.gradle.kts: tests, a signed release APK, a git tag, and a
# release with the APK on Disroot and GitHub (for Obtainium). Codeberg gets the code.
#
#   fish tools/release.fish
#
# Needs ~/.secrets/navette-android.jks and .pass (the release key: never lose it, or installed
# copies can no longer update), and a token per host in ~/.secrets/disroot.token and
# github.token. Tokens are only read where they are used, never printed.

set root (path resolve (status dirname)/..)
cd $root; or exit 1
set ver (string match -rg 'versionName = "([^"]+)"' < app/build.gradle.kts)
set tag v$ver
set apk dist/navette-android-$ver.apk

if test -n "$(git status --porcelain)"
    echo "Commit everything first." >&2
    exit 1
end
# A tag on this very commit means an earlier run got that far: build again and publish.
set tagged false
if git rev-parse -q --verify refs/tags/$tag >/dev/null
    if test (git rev-parse "$tag^{commit}") != (git rev-parse HEAD)
        echo "$tag exists on another commit: raise versionCode and versionName first." >&2
        exit 1
    end
    set tagged true
end

mise exec -- gradle --no-daemon -q testDebugUnitTest assembleRelease; or exit 1
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk $apk
mise exec -- $HOME/.local/share/android-sdk/build-tools/37.0.0/apksigner verify $apk; or begin
    echo "The APK is not signed: is the release key in ~/.secrets?" >&2
    exit 1
end

test $tagged = true; or git tag -a $tag -m "Navette for Android $ver"
git push origin main $tag; or exit 1

# The mirrors only ever get what Disroot has. GitHub carries the APK for Obtainium, as Disroot asks for a
# login; Codeberg gets the code alone.
set cache $HOME/.local/state/codeberg-mirrors/navette-android.git
if not test -d $cache
    git clone -q --mirror ssh://git@git.disroot.org/souzaricardo/navette-android.git $cache
    # Codeberg's host keys are kept apart from ~/.ssh, as for every mirror cache.
    git -C $cache config core.sshCommand "ssh -o UserKnownHostsFile=$HOME/.local/state/codeberg-mirrors/known_hosts -o StrictHostKeyChecking=yes"
end
# Disroot asks for a login over HTTPS, so this reads it as every push does.
git -C $cache -c core.sshCommand=ssh fetch -q --prune origin; or exit 1
# Git reads the token itself, so it is in no command line.
set login '!f() { echo username=CommanderSouza; echo "password=$(cat ~/.secrets/github.token)"; }; f'
git -C $cache -c credential.helper= -c credential.helper=$login push -q https://github.com/CommanderSouza/navette-android.git main $tag; or exit 1
git -C $cache push -q git@codeberg.org:souzaricardo/navette-android.git main $tag
or echo "Codeberg did not take the code: go on without it." >&2

set notes "Navette for Android $ver. Install or update with Obtainium/ObtainX, or download the APK below."
set data (printf '{"tag_name":"%s","name":"%s","body":"%s"}' $tag $ver $notes)

set api https://git.disroot.org/api/v1/repos/souzaricardo/navette-android
set id (curl -sf -X POST $api/releases -H "Authorization: token $(cat $HOME/.secrets/disroot.token)" \
    -H 'Content-Type: application/json' -d $data | string match -rg '"id":\s*(\d+)' | head -n 1)
test -n "$id"
and curl -sf -X POST "$api/releases/$id/assets?name="(path basename $apk) -H "Authorization: token $(cat $HOME/.secrets/disroot.token)" \
    -F attachment=@$apk >/dev/null
and echo "Released $tag on https://git.disroot.org/souzaricardo/navette-android/releases"
or echo "The release on Disroot failed." >&2

set id (curl -sf -X POST https://api.github.com/repos/CommanderSouza/navette-android/releases \
    -H "Authorization: Bearer $(cat $HOME/.secrets/github.token)" -d $data | string match -rg '"id":\s*(\d+)' | head -n 1)
test -n "$id"
and curl -sf -X POST "https://uploads.github.com/repos/CommanderSouza/navette-android/releases/$id/assets?name="(path basename $apk) \
    -H "Authorization: Bearer $(cat $HOME/.secrets/github.token)" \
    -H 'Content-Type: application/vnd.android.package-archive' --data-binary @$apk >/dev/null
and echo "Released $tag on https://github.com/CommanderSouza/navette-android/releases"
or echo "The release on GitHub failed." >&2
