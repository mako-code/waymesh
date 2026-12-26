#!/bin/sh
#
# Copyright (c) Tailscale Inc & AUTHORS
# SPDX-License-Identifier: BSD-3-Clause
#
# check_license_headers.sh checks that source files in the given
# directory tree have a recognized project license header.

check_file() {
	got=$1

	want=$(
		cat <<EOF
// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
EOF
	)
	waymesh=$(printf '%s\n' '// Copyright (c) Waymesh contributors' '// SPDX-License-Identifier: BSD-3-Clause')
	if [ "$got" = "$want" ] || [ "$got" = "$waymesh" ]; then
		return 0
	fi
	return 1
}

if [ "$#" -eq 1 ]; then
	# Pass paths as arguments so even names with whitespace or newlines stay intact.
	exec find "$1" \( -name '*.go' -o -name '*.tsx' -o -name '*.ts' -o -name '*.kt' -o -name '*.java' \) \
		! -name '*.config.ts' ! -path '*/.git/*' ! -path '*/node_modules/*' ! -path '*/android/build/*' \
		-exec /bin/sh "$0" --check "$1" {} +
elif [ "$#" -lt 3 ] || [ "$1" != --check ]; then
	echo "Usage: $0 rootdir" >&2
	exit 1
fi

root=$2
shift 2
fail=0
for file do
	header=$(head -n 2 < "$file") || { fail=1; continue; }
	if [ -n "$header" ] && ! check_file "$header"; then
		fail=1
		printf "%s doesn't have the right copyright header:\n" "${file#"$root"/}"
		printf '%s\n' "$header" | sed -e 's/^/    /g'
	fi
done
exit "$fail"
