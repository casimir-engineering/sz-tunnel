#!/bin/zsh
# Refreshes ui/src/main/assets/china-sites.txt: the sites that connect directly when "Chinese sites" is in the
# list. It merges the domains whose DNS servers are in mainland China, from dnsmasq-china-list
# (https://github.com/felixonmars/dnsmasq-china-list, accelerated-domains.china.conf), with extra.txt here.
set -e
cd "${0:A:h}"
tmp=$(mktemp -d)
curl -fsS -m 120 -o $tmp/accel.conf \
  https://raw.githubusercontent.com/felixonmars/dnsmasq-china-list/master/accelerated-domains.china.conf
{
  sed -nE 's#^server=/([^/]+)/.*#\1#p' $tmp/accel.conf
  grep -vE '^[[:space:]]*(#|$)' extra.txt
} | tr 'A-Z' 'a-z' | LC_ALL=C sort -u > $tmp/china-sites.txt
n=$(wc -l < $tmp/china-sites.txt | tr -d ' ')
(( n > 50000 )) || { echo "only $n domains: the download looks wrong"; exit 1; }
# Our own update check must keep using the tunnel.
grep -qxE 'github(usercontent)?\.com' $tmp/china-sites.txt && { echo "GitHub is in the list: remove it"; exit 1; }
cp $tmp/china-sites.txt ../../ui/src/main/assets/china-sites.txt
rm -r $tmp
echo "$n domains"
