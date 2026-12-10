#!/system/bin/sh
# AnyIMS uninstall script: cleanly removes the synced /data/app update so uninstalling
# the KernelSU / SukiSU / Magisk / APatch module leaves zero residue.

MODDIR=${0%/*}
PKG="io.github.anyims"
if [ -f "$MODDIR/.net_probe.pid" ]; then
    OLD_PID="$(cat "$MODDIR/.net_probe.pid" 2>/dev/null)"
    [ -n "$OLD_PID" ] && kill "$OLD_PID" 2>/dev/null
    rm -f "$MODDIR/.net_probe.pid"
fi
am broadcast --include-stopped-packages -n "$PKG/.poc.PocControlReceiver" -a "io.github.anyims.ACTION_RESTORE_ALL_CELLULAR" >/dev/null 2>&1
sleep 2
pm uninstall "$PKG" >/dev/null 2>&1
rm -rf /data/user_de/0/"$PKG" /data/data/"$PKG" >/dev/null 2>&1
