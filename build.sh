#!/usr/bin/env bash
# Builds release packages into ./dist.
# Usage: ./build.sh [-a] [-f]
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# Same as the project version in build.gradle.kts.
version="$(sed -n 's/^appVersionName *= *"\(.*\)"/\1/p' gradle/libs.versions.toml)-$(git rev-parse --short HEAD)"

build_android() {
	./gradlew -Prelease -PABI=arm64-v8a \
		:androidApp:assembleRelease :androidAppCompanion:assembleRelease :androidMirrorApp:assembleRelease

	local out=build/release
	rm -f dist/*.apk
	cp "$out/androidApp/outputs/apk/release/Fermata-$version-arm64-v8a.apk" dist/
	# Without a signing key the names end with -release-unsigned.
	cp "$out"/androidAppCompanion/outputs/apk/release/*-release*.apk "dist/FermataCompanion-$version.apk"
	cp "$out"/androidMirrorApp/outputs/apk/auto/release/*-release*.apk "dist/FermataMirror-$version.apk"
	cp "$out"/androidMirrorApp/outputs/apk/fs/release/*-release*.apk "dist/FermataMirrorFS-$version.apk"
}

build_flatpak() {
	./gradlew -Prelease :desktopApp:verifyReleaseJars :desktopApp:createReleaseDistributable

	local out=build/release/flatpak
	rm -rf "$out"
	flatpak remote-add --user --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
	flatpak-builder --user --force-clean --disable-rofiles-fuse --install-deps-from=flathub \
		--state-dir="$out/state" --repo="$out/repo" "$out/build" packaging/flatpak/me.aap.fermata.yml

	rm -f dist/*.flatpak
	flatpak build-bundle "$out/repo" "dist/Fermata-$version.flatpak" me.aap.fermata \
		--runtime-repo=https://dl.flathub.org/repo/flathub.flatpakrepo
}

usage() {
	echo "Usage: $0 [-a] [-f]" >&2
	exit 1
}

android=0
flatpak=0
while getopts ":af" opt; do
	case $opt in
		a) android=1 ;;
		f) flatpak=1 ;;
		*) usage ;;
	esac
done
shift $((OPTIND - 1))
[ $# -eq 0 ] || usage

if [ "$android" -eq 0 ] && [ "$flatpak" -eq 0 ]; then
	android=1
	flatpak=1
fi

mkdir -p dist
[ "$android" -eq 0 ] || build_android
[ "$flatpak" -eq 0 ] || build_flatpak
ls -lh dist
