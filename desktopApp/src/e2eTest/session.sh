#!/usr/bin/env bash
set -euo pipefail

if [[ ${1-} == ready ]]; then
	# KWin sets DISPLAY and XAUTHORITY only for its own children.
	cd "$XDG_RUNTIME_DIR"
	export HOME=$PWD/app
	export XDG_CONFIG_HOME=$HOME/config XDG_CACHE_HOME=$HOME/cache XDG_DATA_HOME=$HOME/data XDG_STATE_HOME=$HOME/state
	printenv | grep -E '^(DISPLAY|WAYLAND_DISPLAY|XAUTHORITY|DBUS_SESSION_BUS_ADDRESS|XDG_.*|LANG|HOME|PATH|PULSE_SERVER|ALSA_CONFIG_PATH)=' > env
	mv env ready
	exit
fi

if [[ $# == 0 ]]; then
	[[ ${PWD##*/} == fermata-e2e-* ]] || { echo 'Run with :desktopApp:e2eTest'; exit 1; }
	command -v kwin_wayland >/dev/null || { echo 'e2eTest requires kwin_wayland'; exit 1; }
	export LANG=C.UTF-8 HOME=$PWD XDG_RUNTIME_DIR=$PWD XDG_SESSION_TYPE=wayland
	export XDG_CONFIG_HOME=$PWD/config XDG_CACHE_HOME=$PWD/cache XDG_DATA_HOME=$PWD/data XDG_STATE_HOME=$PWD/state
	export PULSE_SERVER=unix:$PWD/pulse/native ALSA_CONFIG_PATH=/dev/null
	exec setsid dbus-run-session -- bash "$0" start
fi

stop() {
	for pid in $(jobs -pr); do kill "$pid" 2>/dev/null || :; done
	wait
}
trap stop EXIT
trap 'exit 1' TERM INT

wait_socket() {
	until [[ -S $1 ]]; do
		(( SECONDS < 15 )) || { echo "Timed out waiting for $1"; exit 1; }
		read -rt 0.05 _ || (( $? > 128 ))
	done
}

# No hardware monitors: only the policy profile links streams to the null sink.
pipewire &
wait_socket pipewire-0
wireplumber -p policy &
policy=$!
pipewire-pulse &
wait_socket pulse/native
pactl load-module module-null-sink sink_name=fermata
pactl set-default-sink fermata
sinks=$(pactl list short sinks | cut -f2)
[[ $sinks == fermata ]] || { echo "Unexpected sinks: $sinks"; exit 1; }
kill -0 "$policy" || { echo 'WirePlumber exited'; exit 1; }

kwin_wayland --virtual --no-lockscreen --width 1600 --height 900 --xwayland --socket "${PWD##*/}" "bash \"$0\" ready" &
# EOF when the build service closes, including on cancellation.
read -r _ || :
