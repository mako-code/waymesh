#!/bin/sh
#
# Copyright (c) Tailscale Inc & AUTHORS
# SPDX-License-Identifier: BSD-3-Clause

set -x
set -e

apt-get update

apt-get -y install \
	libstdc++6 \
	libz1 \
	make \
	python3 \
	unzip \
	zip

apt-get -y --no-install-recommends install \
	ca-certificates \
	curl \
	gcc \
	git \
	libc6-dev

apt-get -y clean

rm -rf \
   /var/cache/debconf \
   /var/lib/apt/lists \
   /var/lib/apt/dpkg
