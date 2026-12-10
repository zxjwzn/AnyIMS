#!/system/bin/sh
SKIPUNZIP=0

if [ -z "${API:-}" ]; then
  API="$(getprop ro.build.version.sdk 2>/dev/null)"
fi

case "${API:-}" in
  ""|*[!0-9]*)
    abort "! AnyIMS requires Android 14+ (API 34+) for native VoIP audio routing (current API=${API:-unknown})."
    ;;
esac

if [ "$API" -lt 34 ]; then
  abort "! AnyIMS requires Android 14+ (API 34+) for native VoIP audio routing (current API=$API)."
fi

ui_print "- Installing AnyIMS Software ImsService (Android 14+ / API $API)"
ui_print "- Target path: /system_ext/priv-app/AnyIMS"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm_recursive "$MODPATH/system/system_ext" 0 0 0755 0644 u:object_r:system_file:s0
