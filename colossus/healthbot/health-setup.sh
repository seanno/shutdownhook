#!/bin/bash
# Health-agent account for Ubuntu/Debian, kept inside ~healthbot.
#   sudo ./health-setup.sh          install or update (safe to re-run)
#   sudo ./health-setup.sh remove   delete the account, its home and its config
#
# Outside ~healthbot: the account, /etc/sudoers.d/healthbot,
# /etc/cron.d/healthbot, and bubblewrap (plus Ubuntu's AppArmor profile for
# it, if this release needs one).
set -euo pipefail
U=healthbot
H=/home/$U
SUDOERS=/etc/sudoers.d/$U
CRON=/etc/cron.d/$U
SRC=$(cd "$(dirname "$0")" && pwd)
[ "$(id -u)" -eq 0 ] || { echo "run as root" >&2; exit 1; }

if [ "${1:-}" = remove ]; then
  rm -f "$SUDOERS" "$CRON"
  if id "$U" >/dev/null 2>&1; then userdel "$U"; fi
  rm -rf "$H"
  echo "Removed. Left in place: bubblewrap and its AppArmor profile."
  exit 0
elif [ $# -ne 0 ]; then
  echo "usage: $0 [remove]" >&2; exit 2
fi

if ! command -v bwrap >/dev/null || ! command -v visudo >/dev/null; then
  apt-get install -y bubblewrap sudo
fi

# --- account -----------------------------------------------------------
id "$U" >/dev/null 2>&1 || \
  useradd --system --user-group --no-create-home --home-dir "$H" \
          --shell /usr/sbin/nologin "$U"
# adm: most of /var/log.  systemd-journal: the journal, kernel log included.
# Never add docker, disk, sudo, lxd or shadow: each is root, or close to it.
for g in adm systemd-journal; do
  if getent group "$g" >/dev/null; then usermod -aG "$g" "$U"; fi
done

# --- home --------------------------------------------------------------
# Root must own the home and bin/: sudo runs bin/health-root as root, so if
# healthbot could replace that file it would have root. state/ is the agent's
# own space, writable from health-sh. logs/ holds cron output, which the
# agent's shell can't see.
install -d -o root -g "$U" -m 750 "$H" "$H/bin" "$H/app"
install -d -o "$U" -g "$U" -m 700 "$H/state" "$H/logs"

cat > "$H/bin/health-sh" <<'SH'
#!/bin/sh
# Read-only except ~healthbot/state. No network, no host sockets.
# usage: health-sh 'command string'     (starts in ~healthbot/state)
STATE=/home/healthbot/state
[ "$(id -u)" -ne 0 ] || { echo "refusing to run as root" >&2; exit 1; }
[ $# -eq 1 ] || { echo "usage: health-sh 'command'" >&2; exit 2; }
exec /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin LANG=C.UTF-8 \
  timeout -k 5 60 bwrap \
  --ro-bind / / --dev /dev \
  --tmpfs /run --tmpfs /tmp --tmpfs /var/tmp \
  --tmpfs /root --tmpfs /home --bind "$STATE" "$STATE" \
  --unshare-user --unshare-ipc --unshare-uts --unshare-net --unshare-cgroup \
  --disable-userns --cap-drop ALL \
  --new-session --die-with-parent \
  --chdir "$STATE" -- /bin/bash -c "$1"
SH

cat > "$H/bin/health-root" <<'SH'
#!/bin/bash
# usage: health-root LABEL     runs LABEL's command from root-commands.csv
LIST=/home/healthbot/root-commands.csv
PATH=/usr/sbin:/usr/bin:/sbin:/bin
[ $# -eq 1 ] && [[ $1 =~ ^[A-Za-z0-9_-]+$ ]] || { echo "usage: health-root LABEL" >&2; exit 2; }
# Everything in the list runs as root, so only root may be able to change it.
[ -n "$(find "$LIST" -maxdepth 0 -type f -user root ! -perm /022)" ] || {
  echo "refusing: $LIST must be root-owned and not group/other writable" >&2; exit 1; }
while IFS= read -r line || [ -n "$line" ]; do
  line=${line%$'\r'}
  [[ $line == "$1",* ]] || continue
  cd /
  exec timeout -k 5 60 bash -c "${line#*,}" </dev/null
done < "$LIST"
echo "unknown label: $1" >&2; exit 2
SH
cat > "$H/bin/health-nightly" <<'SH'
#!/bin/sh
# Nightly run. Cron calls this as healthbot.
H=/home/healthbot
REPORT=$H/logs/report.md
LOG=$H/logs/last-run.log

. $H/.colossus-env

# stdout is the report, stderr is the log
timeout 2h java -cp $H/app/colossus-1.0-SNAPSHOT.jar \
  com.shutdownhook.colossus.Conversation $H/conversation.json \
  ask "Begin nightly run." > $REPORT 2> $LOG ||
  echo "$(date +%F) ACTION: healthbot run failed or timed out; see last-run.log" >> $REPORT

# always upload, so a failed run shows up too
[ -n "$REPORT_TARGET_URL" ] || exit 0
curl -sSf --max-time 60 -T $REPORT "$REPORT_TARGET_URL" \
  -H "x-ms-blob-type: BlockBlob" \
  -H "Content-Type: text/markdown; charset=utf-8" \
  -H "x-ms-blob-cache-control: no-cache" >> $LOG 2>&1 ||
  echo "report upload failed" >> $LOG
SH
cat > "$H/bin/public-http" <<'SH'
#!/bin/bash
# Fetch each public URL the way users reach it: DNS, any proxy or tunnel, app.
# List lines are "URL [expected-status]"; the default is 200.
# Runs as healthbot, since it doesn't need root.
LIST=/home/healthbot/public-urls.txt

URLS=$(grep -Ev '^[[:space:]]*(#|$)' "$LIST")
[ -n "$URLS" ] || { echo "no URLs listed in $LIST"; exit 0; }

echo "$URLS" | {
  while read -r url expect; do
    (
      out=$(runuser -u healthbot -- curl -sS -o /dev/null --max-time 8 \
              -w '%{http_code} %{time_total}s %{redirect_url}' "$url" 2>&1)
      out=${out//$'\n'/ }
      code=${out%% *}
      [ "$code" = "${expect:-200}" ] && result=OK || result=FAIL
      echo "$result $url (expected ${expect:-200}): $out"
    ) &
  done
  wait
}
SH
chown root:"$U" "$H"/bin/{health-sh,health-root,health-nightly,public-http}
chmod 750 "$H"/bin/{health-sh,health-root,health-nightly,public-http}

# Yours to edit: never overwritten on a re-run.
[ -e "$H/root-commands.csv" ] || cat > "$H/root-commands.csv" <<'CSV'
# label,command   (split at the first comma; the command runs as root in bash)
# Labels: letters, digits, _ and -. Changes apply immediately.
smart,for d in $(lsblk -dnpo NAME | grep -E '^/dev/(sd|nvme)'); do echo "== $d"; smartctl -n standby -H -A $d; echo "(exit $?)"; done
docker,docker ps -a
services,systemctl list-units --type=service --all --no-pager --plain; systemctl list-unit-files --type=service --state=enabled --no-pager
timers,systemctl list-timers --all --no-pager
ports,ss -tulnp
public-http,/home/healthbot/bin/public-http
CSV
chown root:"$U" "$H/root-commands.csv"; chmod 640 "$H/root-commands.csv"

[ -e "$H/public-urls.txt" ] || cat > "$H/public-urls.txt" <<'TXT'
# One public URL per line, optionally followed by the expected status (default 200), e.g.
# https://example.duckdns.org:7083/ 302
TXT
chown root:"$U" "$H/public-urls.txt"; chmod 640 "$H/public-urls.txt"

[ -e "$H/conversation.json" ] || cat > "$H/conversation.json" <<JSON
{
  "ModelInfo": {
    "Provider": "LLAMA",
    "ApiUrl": "http://COLOSSUS-HOST:8091/",
    "ApiId": "qwen-4-35b"
  },

  "SystemPrompt": "sp:$H/systemprompt.md",

  "ToolClasses": [
    { "ClassName": "com.shutdownhook.colossus.HealthBot\$ScriptTool" },
    { "ClassName": "com.shutdownhook.colossus.HealthBot\$RootTool" },
    { "ClassName": "com.shutdownhook.colossus.ToolCalling\$WebSearch_Tool" }
  ],

  "MaxTurns": 100,
  "ToolTimeoutMillis": 3600000,
  "Utility": { "Requests": { "TimeoutMillis": 600000 } },
  "Environment": { "TimeZone": "$(readlink -f /etc/localtime | sed -n 's#^.*/zoneinfo/##p' | grep . || echo UTC)" }
}
JSON
# Secrets for the "_S" settings. Loaded by the cron line.
[ -e "$H/.colossus-env" ] || cat > "$H/.colossus-env" <<'ENV'
#export BRAVE_API_KEY=your-key
# Azure blob SAS URL with write permission; single quotes because it has & in it
#export REPORT_TARGET_URL='https://...'
ENV
if [ ! -e "$H/systemprompt.md" ] && [ -e "$SRC/systemprompt.md" ]; then
  cp "$SRC/systemprompt.md" "$H/"
fi
for f in "$H"/{conversation.json,systemprompt.md,.colossus-env}; do
  if [ -e "$f" ]; then chown root:"$U" "$f"; chmod 640 "$f"; fi
done

# --- sudo: one rule. health-root accepts only labels in root-commands.csv --
t=$(mktemp); trap 'rm -f "$t"' EXIT
cat > "$t" <<SUDO
$U ALL=(root) NOPASSWD: $H/bin/health-root
SUDO
visudo -cqf "$t"
install -o root -g root -m 440 "$t" "$SUDOERS"

# --- cron: never overwritten on a re-run --------------------------------
# Colossus prints only the final report to stdout; its logging goes to stderr.
[ -e "$CRON" ] || cat > "$CRON" <<CRONTAB
# m h dom mon dow user command
15 7 * * * $U $H/bin/health-nightly
CRONTAB
chown root:root "$CRON"; chmod 644 "$CRON"

# --- Ubuntu 24.04+ blocks unprivileged user namespaces without a profile --
P=/etc/apparmor.d/bwrap-userns-restrict
if [ "$(sysctl -n kernel.apparmor_restrict_unprivileged_userns 2>/dev/null || echo 0)" = 1 ] &&
   [ ! -e "$P" ]; then
  apt-get install -y apparmor-profiles
  if [ -e "/usr/share/apparmor/extra-profiles/${P##*/}" ]; then
    install -m 644 "/usr/share/apparmor/extra-profiles/${P##*/}" "$P"
    apparmor_parser -r "$P"
  else
    echo "WARNING: no bwrap AppArmor profile found; health-sh may fail" >&2
  fi
fi

# --- check it ------------------------------------------------------------
check() { setpriv --reuid "$U" --regid "$U" --init-groups "$H/bin/health-sh" "$1"; }
echo; id "$U"
if ! check true; then echo "FAIL: sandbox does not start" >&2; exit 1; fi
if check 'touch /var/log/.w || touch /etc/.w || touch /usr/.w' 2>/dev/null; then
  echo "FAIL: sandbox can write to the host" >&2; exit 1
fi
if ! check 'echo ok > .check' || [ ! -e "$H/state/.check" ] || ! check 'rm .check'; then
  echo "FAIL: sandbox cannot write to $H/state" >&2; exit 1
fi
echo "OK: sandbox can write to $H/state, but not to /etc, /usr or /var/log"
echo "Logs $U cannot read:"
check 'find /var/log ! -readable -prune -print 2>/dev/null | sed "s/^/  /"' || true
echo "Still needed:"
[ -e "$H/app/colossus-1.0-SNAPSHOT.jar" ] || echo "  $H/app/colossus-1.0-SNAPSHOT.jar"
[ -e "$H/systemprompt.md" ] || echo "  $H/systemprompt.md"
grep -q COLOSSUS-HOST "$H/conversation.json" && echo "  the real ApiUrl in $H/conversation.json"
for c in ScriptTool RootTool; do
  grep -q "HealthBot[$]$c" "$H/conversation.json" || echo "  HealthBot\$$c in $H/conversation.json"
done
grep -q '^export BRAVE_API_KEY=.' "$H/.colossus-env" || echo "  the Brave key in $H/.colossus-env (for web search)"
grep -q '^export REPORT_TARGET_URL=.' "$H/.colossus-env" || echo "  REPORT_TARGET_URL in $H/.colossus-env (to upload the report)"
grep -Evq '^[[:space:]]*(#|$)' "$H/public-urls.txt" || echo "  URLs in $H/public-urls.txt (for the public-http label)"
grep -q '^public-http,' "$H/root-commands.csv" || echo "  the public-http label in $H/root-commands.csv"
grep -q 'bin/health-nightly' "$CRON" || echo "  $CRON still has the old command; delete it and re-run this script"
command -v java >/dev/null || echo "  java"
command -v cron >/dev/null || echo "  cron"
echo "Root commands ($H/root-commands.csv):"
grep -Ev '^(#|$)' "$H/root-commands.csv" | sed 's/^/  /' || true
echo "Sockets outside /run (the sandbox does not hide these):"
ss -xlH 2>/dev/null | awk '$5 ~ /^\// && $5 !~ /^\/(run|var\/run|tmp|root|home)\//{print "  " $5}' | sort -u || true
