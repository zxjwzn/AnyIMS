#!/system/bin/sh
# AnyIMS boot service script (KernelSU / Magisk / APatch compatible)

MODDIR=${0%/*}
PKG="io.github.anyims"
PRIV_APK="/system_ext/priv-app/AnyIMS/AnyIMS.apk"
DE_BASE="/data/user_de/0/$PKG"
PROBE_PID_FILE="$MODDIR/.net_probe.pid"

filter_mangle_rules() {
    # Keep structural lines (-N/-P), TPROXY/MARK/owner/skuid rules, UDP 500/4500 rules, and
    # custom chain jumps; drop bulk IP/CIDR-only RETURN/ACCEPT bypass noise before capping.
    sed -nE '
        /^-[NP][[:space:]]/{
            p
            d
        }
        /[Tt][Pp][Rr][Oo][Xx][Yy]|[Ff][Ww][Mm][Aa][Rr][Kk]|[Mm][Aa][Rr][Kk]|[Oo][Ww][Nn][Ee][Rr]|[Ss][Kk][Uu][Ii][Dd]/{
            p
            d
        }
        /--[Dd][Pp][Oo][Rr][Tt][Ss]?([[:space:]]+|.*[^0-9])(500|4500)([^0-9]|$)/{
            p
            d
        }
        /[[:space:]]-[ds][[:space:]]+[0-9A-Fa-f.:]+(\/[0-9]+)?[[:space:]].*-j[[:space:]]+(RETURN|ACCEPT)([[:space:]]|$)/d
        /(-p[[:space:]]+[Uu][Dd][Pp]([[:space:]]|$)|-j[[:space:]]+[^[:space:]]+)/{
            p
            d
        }
    ' | head -n 1200
}

filter_nft_rules() {
    # Keep table/chain structure, TPROXY/mark/skuid/owner rules, UDP 500/4500 rules, and
    # custom chain jumps; strip bulk CIDR set elements and CIDR-only return/accept noise.
    sed -nE '
        /^[[:space:]]*(table|chain)[[:space:]]|^[[:space:]]*\}[[:space:]]*$/{
            p
            d
        }
        /[Tt][Pp][Rr][Oo][Xx][Yy]|[Ff][Ww][Mm][Aa][Rr][Kk]|[Mm][Aa][Rr][Kk]|[Ss][Kk][Uu][Ii][Dd]|[Oo][Ww][Nn][Ee][Rr]|[Dd][Pp][Oo][Rr][Tt]([[:space:]]|.*[^0-9])(500|4500)([^0-9]|$)/{
            p
            d
        }
        /^[[:space:]]*elements[[:space:]]*=|^[[:space:]]*[0-9A-Fa-f.:]+\/[0-9]+/d
        /^[[:space:]]*ip6?[[:space:]]+[sd]addr[[:space:]]+.*[[:space:]](return|accept)([[:space:]]|$)/d
        /([[:space:]]|^)(udp|jump|goto|return|accept)([[:space:]]|$)/{
            p
            d
        }
    ' | head -n 1200
}

write_tproxy_probe() {
    [ -d "$DE_BASE" ] || return 0
    FILES_DIR="$DE_BASE/files"
    UID_GID="$(stat -c '%u:%g' "$DE_BASE" 2>/dev/null)"
    APP_UID="${UID_GID%%:*}"
    [ -n "$APP_UID" ] || return 0

    set -- $(ls -Zd "$DE_BASE" 2>/dev/null)
    SECTX="$1"

    if [ ! -d "$FILES_DIR" ]; then
        mkdir -p "$FILES_DIR" 2>/dev/null || return 0
        chown "$UID_GID" "$FILES_DIR" 2>/dev/null
        [ -n "$SECTX" ] && chcon "$SECTX" "$FILES_DIR" 2>/dev/null
        chmod 0700 "$FILES_DIR" 2>/dev/null
    fi

    TMP="$FILES_DIR/tproxy_probe.tmp"
    DST="$FILES_DIR/tproxy_probe.txt"

    IP4_RULES="$(ip -4 rule show 2>/dev/null)"
    IP6_RULES="$(ip -6 rule show 2>/dev/null)"

    {
        printf '[META]\n'
        printf 'ts=%s\n' "$(date +%s 2>/dev/null || echo 0)"
        printf 'app_uid=%s\n' "$APP_UID"

        printf '[IP4_RULE]\n'
        printf '%s\n' "$IP4_RULES"

        printf '[IP6_RULE]\n'
        printf '%s\n' "$IP6_RULES"

        printf '[LO_TABLES]\n'
        TABLES="$(printf '%s\n%s\n' "$IP4_RULES" "$IP6_RULES" | sed -nE 's/.*fwmark.*lookup[[:space:]]+([A-Za-z0-9_.-]+).*/\1/p' | sort -u)"
        for T in $TABLES; do
            case "$T" in
                local|main|default|unspec|0|97|98|99|253|254|255|legacy_system|legacy_network|local_network)
                    continue
                    ;;
            esac
            R4="$(ip -4 route show table "$T" 2>/dev/null | grep 'dev lo')"
            R6="$(ip -6 route show table "$T" 2>/dev/null | grep 'dev lo')"
            if [ -n "$R4" ] || [ -n "$R6" ]; then
                printf 'TABLE %s\n' "$T"
                [ -n "$R4" ] && printf '%s\n' "$R4"
                [ -n "$R6" ] && printf '%s\n' "$R6"
            fi
        done

        printf '[IPTABLES_MANGLE]\n'
        {
            iptables -t mangle -S 2>/dev/null
            ip6tables -t mangle -S 2>/dev/null
        } | filter_mangle_rules

        if command -v nft >/dev/null 2>&1; then
            printf '[NFT_RULESET]\n'
            nft list ruleset 2>/dev/null | filter_nft_rules
        fi
    } > "$TMP" 2>/dev/null

    chown "$UID_GID" "$TMP" 2>/dev/null
    [ -n "$SECTX" ] && chcon "$SECTX" "$TMP" 2>/dev/null
    chmod 0600 "$TMP" 2>/dev/null
    mv -f "$TMP" "$DST" 2>/dev/null
}

# Detached event-driven watcher mode (zero CPU while idle)
if [ "$1" = "--watch" ]; then
    trap 'kill $(jobs -p) 2>/dev/null; exit 0' TERM INT
    write_tproxy_probe
    LAST_TS=0
    while [ -d "$MODDIR" ]; do
        ip monitor rule link 2>/dev/null | while IFS= read -r _evt; do
            NOW="$(date +%s 2>/dev/null || echo 0)"
            if [ "$NOW" -gt "$LAST_TS" ]; then
                sleep 1
                write_tproxy_probe
                LAST_TS="$(date +%s 2>/dev/null || echo 0)"
            fi
        done
        sleep 5
    done
    exit 0
fi

# Wait for Android boot & PackageManager readiness
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 3

# Under KernelSU/APatch default umount_modules, module bind-mounts under /system_ext
# are unmounted in non-root app mount namespaces, which prevents io.github.anyims
# from reading its own APK at /system_ext/priv-app/AnyIMS/AnyIMS.apk.
# Installing the exact same APK as an update into /data/app preserves
# SYSTEM | UPDATED_SYSTEM_APP | PRIVILEGED flags and all privapp-permissions
# while keeping the APK readable inside the app's unmounted namespace.
if [ -f "$PRIV_APK" ]; then
    CUR_LINE="$(pm path "$PKG" 2>/dev/null | head -n 1)"
    CUR_APK="${CUR_LINE#package:}"
    NEED_SYNC=0
    case "$CUR_APK" in
        /system_ext/*|/system/*|"")
            NEED_SYNC=1
            ;;
        *)
            if [ -f "$CUR_APK" ]; then
                PRIV_HASH="$(sha256sum "$PRIV_APK" 2>/dev/null | awk '{print $1}')"
                CUR_HASH="$(sha256sum "$CUR_APK" 2>/dev/null | awk '{print $1}')"
                if [ -n "$PRIV_HASH" ] && [ "$PRIV_HASH" != "$CUR_HASH" ]; then
                    NEED_SYNC=1
                fi
            else
                NEED_SYNC=1
            fi
            ;;
    esac
    if [ "$NEED_SYNC" = "1" ]; then
        pm install -r -d "$PRIV_APK" >/dev/null 2>&1
    fi
    pm grant "$PKG" android.permission.READ_PHONE_STATE >/dev/null 2>&1
    pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1
    pm grant "$PKG" android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1
fi

# Allow MIUI/HyperOS auto-start (OP 10008) so BOOT_COMPLETED & standby PendingIntent wakes
# are not dropped by BroadcastQueueInjector (harmless no-op on non-MIUI ROMs).
case "$(appops get "$PKG" 10008 2>/dev/null)" in
    *MIUIOP*)
        appops set "$PKG" 10008 allow >/dev/null 2>&1
        ;;
esac

# Stop any previous watcher instance cleanly before starting a fresh one
if [ -f "$PROBE_PID_FILE" ]; then
    OLD_PID="$(cat "$PROBE_PID_FILE" 2>/dev/null)"
    if [ -n "$OLD_PID" ]; then
        kill "$OLD_PID" 2>/dev/null
    fi
fi
pkill -f "$MODDIR/service.sh --watch" 2>/dev/null

# Refresh once synchronously, then launch detached netlink watcher
write_tproxy_probe
if command -v setsid >/dev/null 2>&1; then
    setsid sh "$MODDIR/service.sh" --watch </dev/null >/dev/null 2>&1 &
else
    nohup sh "$MODDIR/service.sh" --watch </dev/null >/dev/null 2>&1 &
fi
echo "$!" > "$PROBE_PID_FILE" 2>/dev/null

# Trigger AnyIMS boot restore directly as root: bypasses OEM autostart blockers
# (HyperOS / ColorOS / OriginOS / Flyme / MagicOS) and also covers post-APK-sync restarts.
# Shares BootRestoreTracker with native BOOT_COMPLETED so already-restored slots are a NO_OP.
am broadcast --include-stopped-packages \
    -n "$PKG/.poc.PocControlReceiver" \
    -a "io.github.anyims.ACTION_BOOT_RESTORE" >/dev/null 2>&1
