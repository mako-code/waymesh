#!/bin/sh
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
#
# Sample an already running Waymesh process. Set ANDROID_SERIAL when more
# than one target is attached. No settings or counters are changed.
set -eu
seconds=${1:-60}
case "$seconds" in
    ''|*[!0-9]*) echo "Usage: $0 [positive seconds]" >&2; exit 2 ;;
esac
if [ "$seconds" -lt 1 ]; then
    echo "Expected a positive interval in seconds" >&2
    exit 2
fi

app=${WAYMESH_PACKAGE:-app.waymesh.android.debug}
process_id() {
    adb shell pidof "$app" | tr -d '\r'
}
pid=$(process_id)
case "$pid" in
    ''|*[!0-9]*) echo "Expected one running Waymesh process on the selected device" >&2; exit 1 ;;
esac

sample() {
    # Keep only numeric counters. The complete dumps may contain window names.
    adb shell dumpsys gfxinfo "$app" | awk '
        /^Stats since:/ { epoch = $3 }
        /^Total frames rendered:/ { frames = $4 }
        /^Janky frames:/ { if (epoch && frames != "") { print epoch, frames, $3; exit } }
    '
}
cpu_time() {
    adb shell top -b -n 1 -p "$pid" | awk -v pid="$pid" '
        # Android top may combine the S and %CPU headings in batch mode.
        $1 == pid { for (i = 2; i <= NF; i++) if ($i ~ /^[0-9]+:[0-9]/) { print $i; exit } }
    '
}

start=$(sample)
before=$(cpu_time)
sleep "$seconds"
after=$(cpu_time)
end=$(sample)
if [ "$(process_id)" != "$pid" ]; then
    echo "The process changed during the sample" >&2
    exit 1
fi

printf '%s\n%s\n' "$start" "$end" | awk -v duration="$seconds" '
    NR == 1 { epoch = $1; frames = $2; jank = $3 }
    NR == 2 {
        if (NF != 3 || !epoch || epoch != $1 || $2 < frames || $3 < jank) {
            print "Missing or reset frame counters. Keep the same screen open." > "/dev/stderr"
            exit 1
        }
        printf "%d s: %d additional frames, %d flagged as janky\n", duration, $2-frames, $3-jank
    }
'
printf 'Process CPU time: %s to %s\n' "${before:-unavailable}" "${after:-unavailable}"
# meminfo may trigger GC. Collect it only after the measured interval.
adb shell dumpsys meminfo "$app" | awk '/TOTAL PSS:/ { print "Final PSS:", $3, "KiB"; exit }'
