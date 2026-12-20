# healthbot

A nightly AI health check for a Linux server (Ubuntu/Debian).

Cron starts a Colossus conversation as the unprivileged user `healthbot`. The model runs on Colossus over the local network. It can look at almost everything on the server through a sandboxed shell, and can write only to its own `state` directory, where it keeps its memory and reports.

## Files

Keep these two together:

| File | Purpose |
|---|---|
| `health-setup.sh` | Installs, updates or removes everything below except the jar |
| `systemprompt.md` | The prompt; copied into place on first install |

### Inside `/home/healthbot`

| Path | Purpose |
|---|---|
| `bin/health-sh` | Sandboxed shell |
| `bin/health-root` | Runs a root command by label |
| `bin/health-nightly` | The nightly run: Colossus, then the report upload |
| `bin/public-http` | Fetches each URL in `public-urls.txt` from outside, for the `public-http` label |
| `root-commands.csv` | The approved root commands |
| `public-urls.txt` | This machine's public URLs; starts empty |
| `app/colossus-1.0-SNAPSHOT.jar` | Colossus; you supply this |
| `conversation.json` | Model, tools and limits |
| `systemprompt.md` | The prompt |
| `.colossus-env` | Secrets: the Brave search key and the report upload URL |
| `state/` | The agent's own space, kept between runs |
| `logs/report.md` | The latest report, or a failure message |
| `logs/last-run.log` | Colossus's log from the last run |

`healthbot` can write only to `state/` and `logs/`. Root owns everything else. The agent's shell can see `state/` but nothing else here.

Re-running the setup script replaces the four scripts in `bin/` and resets ownership. It never overwrites the CSV, `public-urls.txt`, `conversation.json`, the prompt, `.colossus-env`, the cron file or `state/`.

> **Never give `healthbot` ownership of its home directory or `bin/`.** Sudo runs `bin/health-root` as root, so being able to replace that file means having root.

### Outside the home directory

- The `healthbot` account: no password, no login shell, in the groups `adm` and `systemd-journal`
- `/etc/sudoers.d/healthbot`: one rule, allowing `bin/health-root`
- `/etc/cron.d/healthbot`: the schedule
- The `bubblewrap` package and, if this Ubuntu release needs it, `/etc/apparmor.d/bwrap-userns-restrict` (with the `apparmor-profiles` package). That profile applies to every use of `bwrap` on the machine.

Never add `healthbot` to `docker`, `disk`, `sudo`, `lxd` or `shadow`. Each is root or close to it.

## Install

Needs Java 17 or later and cron. Install `smartmontools` too if you want the `smart` label.

```sh
sudo ./health-setup.sh
sudo install -o root -g healthbot -m 640 colossus-1.0-SNAPSHOT.jar /home/healthbot/app/
sudoedit /home/healthbot/conversation.json
sudoedit /home/healthbot/.colossus-env
```

In `conversation.json`, set `ApiUrl` to your Colossus server. In `.colossus-env`, set `export BRAVE_API_KEY=...` and `export REPORT_TARGET_URL='...'`. The URL needs single quotes because it contains `&`, and its SAS must allow writes so each night can overwrite the last report. Without it, the report is just kept in `logs/`.

The setup script checks that the sandbox can write to `state/` and not to the host. It then lists logs `healthbot` can't read, anything still missing, the root commands, and any sockets the sandbox doesn't hide.

### First checks on a new server

```sh
sudo -u healthbot /home/healthbot/bin/health-sh 'df -h /; ps aux | wc -l; journalctl -n 5 --no-pager'
sudo -u healthbot sudo -n /home/healthbot/bin/health-root services
ls -d /var/log/journal
```

If `/var/log/journal` doesn't exist, the journal is kept only in `/run`, which the sandbox hides. Create the directory and restart `systemd-journald` to make it persistent.

## Day to day

| Task | Command |
|---|---|
| Look around in `state/` | `sudo -u healthbot /home/healthbot/bin/health-sh 'ls -lR'` |
| Read the agent's memory | `sudo -u healthbot cat -v /home/healthbot/state/notes.md` |
| Read the latest report, with any requests | `sudo cat -v /home/healthbot/logs/report.md` |
| Last run's log and errors | `sudo less /home/healthbot/logs/last-run.log` |
| Change root commands | `sudoedit /home/healthbot/root-commands.csv` |
| Run now | `sudo -u healthbot /home/healthbot/bin/health-nightly` |
| Change the schedule, or pause | `sudoedit /etc/cron.d/healthbot` |
| Remove everything | `sudo ./health-setup.sh remove` |

- The job runs at 07:15 server time (11:15 PM Pacific on a UTC server) and is stopped after 2 hours.
- The report is uploaded after every run, including failed ones. If the upload fails, the reason is at the end of `last-run.log`. SAS URLs expire, so note the date.
- `logs/report.md` is replaced every run. It is empty while a run is in progress, and ends with an `ACTION` line if the run fails or times out. The first line carries the date, so an old report is easy to spot if a run never started.
- To start the agent's memory over, empty `state/`.
- Use `sudo -u healthbot`, not plain `sudo`, for anything in `state/`. The agent controls that directory, and a link it made there could point root at another file.
- `remove` deletes all of `/home/healthbot`, including the agent's memory and reports. It leaves the `bubblewrap` and AppArmor pieces in place.

## The scripts

### `health-sh 'command'`

Runs one command string in bash inside a bubblewrap sandbox, starting in `/home/healthbot/state`. It refuses to run as root.

- `state/` is fully writable, and changes are kept.
- The rest of the filesystem is read-only. `/tmp`, `/var/tmp`, `/run`, `/root` and the rest of `/home` are empty scratch space, discarded after each command.
- There is no network and no access to host sockets under `/run`.
- It has no capabilities, and sudo doesn't work inside it.
- The environment is cleared.
- Commands are stopped after 60 seconds.

It can see all processes with their full command lines, CPU, memory and disk use, and most of `/var/log` and the journal.

Expected oddities:

- Other users' files and processes appear as owned by `nobody`.
- `systemctl`, `docker` and host network state don't work; root commands cover them.
- Other users' process environments, open files and JVM internals (`jcmd`) aren't readable.

### `health-root LABEL`

Looks up one label in `root-commands.csv` and runs its command as root in bash, with a 60-second limit. It takes no other arguments. It refuses to run if the file isn't root-owned or if anyone else can write to it.

### `root-commands.csv`

One `label,command` per line, split at the first comma only. Lines starting with `#` are comments. Labels use letters, digits, `_` and `-`. Changes apply on the next call.

| Starter label | What it shows |
|---|---|
| `smart` | SMART health for each SATA and NVMe disk, without waking sleeping ones |
| `docker` | All containers |
| `services` | All systemd services and their state, then which are enabled at boot |
| `timers` | systemd timers, with last and next run |
| `ports` | Listening ports and the processes that own them |
| `public-http` | Each URL in `public-urls.txt`, fetched the way users reach it, with OK or FAIL |

`public-urls.txt` takes one URL per line, optionally followed by the expected status, such as `302` for an app that redirects to a login page. All URLs are fetched at once with an 8-second limit, as `healthbot` rather than root. The model can't see the script or the list, so tell it in `notes.md` what to expect.

The agent asks for new ones in the Requests section of its report, as `label,command` lines, and repeats them until they are granted. To approve one, copy its line into `root-commands.csv` by hand. First check that the command changes nothing, finishes on its own, prints nothing you wouldn't send to the model, and doesn't run or read anything in `state/`.

## The conversation

`health-nightly` runs `Conversation` in `ask` mode with the message "Begin nightly run." It saves the final report to `logs/report.md`; the agent also keeps a dated copy in `state/reports/`.

### Tools

`ToolClasses` in `conversation.json` starts with the first three of these:

| Tool | Notes |
|---|---|
| Shell | `HealthBot$ScriptTool`. Runs `["/home/healthbot/bin/health-sh", command]` |
| Root command | `HealthBot$RootTool`. Runs `["sudo", "-n", "/home/healthbot/bin/health-root", label]` |
| Web search | `ToolCalling$WebSearch_Tool`. Reads `BRAVE_API_KEY` from the environment |
| Subagent (optional) | `ToolCalling$SubAgent_Tool`. Must have a `Config`, even an empty `{}` |

If you change the shell or root tool, keep these:

- Pass the command as an argument list to `ProcessBuilder`. Building a string for `bash -c` would let the model run commands outside the sandbox.
- Merge stderr into the output and report a nonzero exit status.
- Cap the output, at around 30,000 characters, and say when it was cut.
- Put the labels and commands from `root-commands.csv` in the root tool's description, reading the file on each run.

The agent can search the web but can't open pages. To let it open them later, first make `ToolCalling$WebRequest_Tool` reject anything but `http` and `https` URLs: with `summarize` on, it accepts `file://` and can read any file `healthbot` can. Then add it, with `MaxLength` set in its `Config`.

Subagents get the same tools, limits and system prompt as the main agent, so one would run the whole health check unless told otherwise. If you add the tool, add this near the top of the prompt:

> If your first message is a specific task instead of "Begin nightly run", you are a subagent. Do only that task, don't touch `notes.md` or `reports/`, don't start subagents, and reply with what you found and the evidence. The sections on judgment and tools below still apply to you; the rest doesn't.

And this to its Tools section:

> Use a subagent for a self-contained investigation that would fill this conversation with output. It knows nothing about your run, so give it the full context. Run one at a time.

### The search key

`health-nightly` loads `.colossus-env` before starting Colossus. The file is readable only by root and `healthbot`, and the agent's shell can't see it or Colossus's environment. To run by hand, use `health-nightly` so the key is loaded. Don't pass the key on the command line, where `ps` would show it to the agent.

### Other settings

| Setting | Value | Why |
|---|---|---|
| `ModelInfo` | Colossus URL and model | The built-in model list points at `localhost` |
| `MaxTurns` | 100 | Room to explore (default 50) |
| `ToolTimeoutMillis` | 1 hour | A subagent counts as one tool call, and a tool that times out ends the whole run (default 10 minutes) |
| `Utility.Requests.TimeoutMillis` | 10 minutes | Time allowed per model response (default 1 minute) |
| `Environment.TimeZone` | The server's | Colossus assumes UTC otherwise |

`AutoEnv` is on by default in Colossus. It adds the time zone (and `Environment.LocationString`, if set) to the system prompt and the current time to each user message, so the cron command doesn't pass the date. This needs a Colossus build where `Conversation.addUserMessage` adds the timestamp.

To record every model request and response, set `VerboseLogPath` to `/home/healthbot/logs/verbose`. It grows quickly, so use it only for debugging.

### What the agent keeps in `state/`

The agent organizes this directory itself. These names are fixed:

| File | Contents |
|---|---|
| `notes.md` | Its memory, read at the start of each run and edited at the end. To tell the agent something lasting, add a line marked "from the owner" |
| `notes.prev.md` | The notes before the last edit |
| `metrics.csv` | Measurements over time, append-only |
| `reports/YYYY-MM-DD.md` | One report per run |

## Monitored services

The Java processes run as systemd services under the user `shutdownhook`. They need no configuration here: the agent finds them through the `services` label and `ps`, and reads their console output from the journal.

Console output is stored at `info` priority even when it contains an error, so `journalctl -p err` misses those errors. The prompt says so.

## Limits to know about

- **Searches leave the network.** Log text is untrusted, so a malicious log line could get server details put into a search. They would go only to Brave, not to a site an attacker picks. The prompt forbids it, but nothing enforces it. Each query appears in `last-run.log`.
- **Opening web pages would be riskier,** because the agent could then send data to any address.
- **Nothing caps the size of `state/`.** The prompt asks the agent to keep it small. A runaway command could still fill the disk.
- **Proposed fixes are untested.** The agent can't try them, and log text or search results could have influenced them. Read and understand each command before running it.
- **Never run anything from `state/` outside the sandbox,** including scripts the agent wrote.
- **The agent can stop its own run,** because its commands and Colossus share a user.
- **Sockets outside `/run` aren't hidden.** The setup script lists them; check any that appear.
- **A kernel vulnerability could get past the sandbox.** Keep the kernel and `bubblewrap` patched.
