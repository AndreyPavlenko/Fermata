#!/bin/sh
# Host packages for building the dependencies (depends/build.gradle.kts) and native code on Debian/Ubuntu.
# meson and ninja are installed by Gradle into depends/work/venv.
# Usage: sudo ./install_depends.sh [android]
# android omits the libraries that only desktop builds link against.
set -e

desktop='
	libasound2-dev
	libdbus-1-dev
	libdrm-dev
	libegl1-mesa-dev
	libgl1-mesa-dev
	libpulse-dev
	libva-dev
	libwayland-dev
	libx11-dev
	libx11-xcb-dev
'
[ "$1" != android ] || desktop=

apt-get update
apt-get install -y \
	bison \
	build-essential \
	ccache \
	cmake \
	flex \
	git \
	glslc \
	libvulkan-dev \
	nasm \
	patchelf \
	pkg-config \
	python3-venv \
	$desktop
