#!/usr/bin/env fish
# Publishes the version in app/build.gradle.kts: tests, a signed release APK, a git tag, and a
# release with the APK on Disroot and Codeberg (for Obtainium/ObtainX).
#
#   fish tools/release.fish
#
# Needs ~/.secrets/navette-android.jks and .pass (the release key: never lose it, or installed
# copies can no longer update), and a token per host in ~/.secrets/disroot.token and
# codeberg.token. A host whose token file is empty is skipped. Tokens are only read inside
# the curl commands, never printed.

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

# Codeberg only ever gets what Disroot has (see the Codeberg mirror rules).
set cache $HOME/.local/state/codeberg-mirrors/navette-android.git
if not test -d $cache
    git clone -q --mirror ssh://git@git.disroot.org/souzaricardo/navette-android.git $cache
    # Codeberg's host keys are kept apart from ~/.ssh, as for every mirror cache.
    git -C $cache config core.sshCommand "ssh -o UserKnownHostsFile=$HOME/.local/state/codeberg-mirrors/known_hosts -o StrictHostKeyChecking=yes"
end
# Disroot asks for a login over HTTPS, so this reads it as every push does.
git -C $cache -c core.sshCommand=ssh fetch -q --prune origin; or exit 1
git -C $cache push -q git@codeberg.org:souzaricardo/navette-android.git main $tag; or exit 1

set notes "Navette for Android $ver. Install or update with Obtainium/ObtainX, or download the APK below."
for host in git.disroot.org:disroot codeberg.org:codeberg
    set server (string split : $host)[1]
    set token_file $HOME/.secrets/(string split : $host)[2].token
    if not test -s $token_file
        echo "Skipping $server: $token_file is empty."
        continue
    end
    set api https://$server/api/v1/repos/souzaricardo/navette-android
    set id (curl -sf -X POST $api/releases -H "Authorization: token $(cat $token_file)" \
        -H 'Content-Type: application/json' \
        -d (printf '{"tag_name":"%s","name":"%s","body":"%s"}' $tag $ver $notes) | string match -rg '"id":(\d+)' | head -n 1)
    if test -z "$id"
        echo "Could not create the release on $server." >&2
        continue
    end
    curl -sf -X POST "$api/releases/$id/assets?name="(path basename $apk) -H "Authorization: token $(cat $token_file)" \
        -F attachment=@$apk >/dev/null
    and echo "Released $tag on https://$server/souzaricardo/navette-android/releases"
    or echo "Uploading the APK to $server failed." >&2
end
