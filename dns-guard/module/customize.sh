#!/system/bin/sh
# Both KernelSU and Magisk may reset modes after extracting the ZIP.
ui_print "- Configuring WG DNS Guard"
BIN="$MODPATH/bin/wg-dnsproxyd"
[ -f "$BIN" ] && [ ! -L "$BIN" ] && [ ! -L "$MODPATH/bin" ] || abort "! Missing or invalid wg-dnsproxyd"
set_perm "$MODPATH/bin" 0 0 0755
set_perm "$BIN" 0 0 0755
for file in service.sh action.sh uninstall.sh; do
    set_perm "$MODPATH/$file" 0 0 0755
done
[ -x "$BIN" ] || abort "! Could not set executable mode on wg-dnsproxyd"
