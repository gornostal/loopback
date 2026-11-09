#!/usr/bin/env python3
"""Loopback presence: switch the globally installed Loopback skills off while you're at the desktop.

At the laptop, agents should ask in the terminal; away from it, they should reach your phone. This
watches the GNOME/Pantheon session (elementary OS: Gala implements org.gnome.Mutter.IdleMonitor and
org.gnome.ScreenSaver) and:

  - you're active (input within LOOPBACK_IDLE_SECONDS, screen unlocked) -> skills disabled
  - you're away (idle that long, screen locked, or no desktop session)  -> skills enabled

Disabling renames <skill dir>/SKILL.md to SKILL.md.disabled, so agents stop seeing the skill but
loopback.py stays put and an agent already waiting on an answer can keep polling with `wait <id>`.
Only global installs are touched (~/.claude/skills/<skill>, ~/.codex/skills/<skill>); if none
exist, it does nothing. On stop (logout, `systemctl --user stop`, uninstall) every skill is re-enabled.

Usage:
  loopback-presence.py install     copy this script + the unit, enable and start it (systemd --user)
  loopback-presence.py uninstall   stop the unit (re-enables the skills) and remove it
  loopback-presence.py status      print presence and each skill's state
  loopback-presence.py run         the loop the unit runs

Plain Python >= 3.8, standard library only; talks to D-Bus through `gdbus`.
"""

import os
import re
import shutil
import signal
import subprocess
import sys
import time

HOME = os.path.expanduser("~")
SKILLS = ["loopback", "loopback-notify"]
AGENT_DIRS = [".claude", ".codex"]
ON, OFF = "SKILL.md", "SKILL.md.disabled"

UNIT = "loopback-presence.service"
HERE = os.path.dirname(os.path.abspath(__file__))
INSTALLED_SCRIPT = os.path.join(HOME, ".local", "share", "loopback", "loopback-presence.py")
INSTALLED_UNIT = os.path.join(
    os.environ.get("XDG_CONFIG_HOME") or os.path.join(HOME, ".config"), "systemd", "user", UNIT
)

IDLE_SECONDS = int(os.environ.get("LOOPBACK_IDLE_SECONDS", "300"))
POLL_SECONDS = int(os.environ.get("LOOPBACK_POLL_SECONDS", "10"))


def log(msg):
    print(msg, flush=True)


# ---- skills -----------------------------------------------------------------------------------


def installed_skills():
    """Global skill dirs that hold a SKILL.md or a SKILL.md.disabled."""
    found = []
    for agent in AGENT_DIRS:
        for skill in SKILLS:
            d = os.path.join(HOME, agent, "skills", skill)
            if os.path.isfile(os.path.join(d, ON)) or os.path.isfile(os.path.join(d, OFF)):
                found.append(d)
    return found


def is_enabled(skill_dir):
    return os.path.isfile(os.path.join(skill_dir, ON))


def set_enabled(skill_dir, enabled):
    """Returns True if anything changed."""
    on, off = os.path.join(skill_dir, ON), os.path.join(skill_dir, OFF)
    if enabled:
        if os.path.isfile(on):
            if os.path.isfile(off):  # reinstalled while disabled: the fresh SKILL.md wins
                os.remove(off)
            return False
        os.replace(off, on)
    else:
        if not os.path.isfile(on):
            return False
        os.replace(on, off)  # also overwrites a stale .disabled left from before a reinstall
    return True


def apply(enabled):
    changed = []
    for d in installed_skills():
        try:
            if set_enabled(d, enabled):
                changed.append(d.replace(HOME, "~", 1))
        except OSError as e:
            log("! %s: %s" % (d, e))
    if changed:
        log("%s %s" % ("enabled " if enabled else "disabled", ", ".join(changed)))


# ---- presence ---------------------------------------------------------------------------------


def gdbus_call(dest, path, method):
    out = subprocess.run(
        ["gdbus", "call", "--session", "--dest", dest, "--object-path", path, "--method", method],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True, timeout=5,
    )
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip() or "gdbus exited %d" % out.returncode)
    return out.stdout.strip()


def presence():
    """('active' | 'away', reason)."""
    try:
        locked = gdbus_call("org.gnome.ScreenSaver", "/org/gnome/ScreenSaver", "org.gnome.ScreenSaver.GetActive")
        if "true" in locked:
            return "away", "screen locked"
        idle = gdbus_call(
            "org.gnome.Mutter.IdleMonitor", "/org/gnome/Mutter/IdleMonitor/Core",
            "org.gnome.Mutter.IdleMonitor.GetIdletime",
        )
        m = re.search(r"(\d+)", idle)
        if not m:
            raise RuntimeError("unexpected GetIdletime reply: %s" % idle)
        idle_s = int(m.group(1)) // 1000
    except (OSError, RuntimeError, subprocess.SubprocessError) as e:
        return "away", "desktop not reachable (%s)" % e
    if idle_s >= IDLE_SECONDS:
        return "away", "idle %ds" % idle_s
    return "active", "idle %ds" % idle_s


# ---- commands ---------------------------------------------------------------------------------


def cmd_run():
    def stop(signum, _frame):
        apply(True)
        log("stopped (signal %d), skills left enabled" % signum)
        sys.exit(0)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    log("watching: away after %ds idle or when locked, polling every %ds" % (IDLE_SECONDS, POLL_SECONDS))
    last = None
    while True:
        if installed_skills():
            state, reason = presence()
            if state != last:
                log("%s (%s)" % (state, reason))
                last = state
            apply(state == "away")
        else:
            last = None
        time.sleep(POLL_SECONDS)


def cmd_status():
    state, reason = presence()
    print("presence: %s (%s; away after %ds)" % (state, reason, IDLE_SECONDS))
    skills = installed_skills()
    if not skills:
        print("no globally installed Loopback skills")
    for d in skills:
        print("  %-8s %s" % ("enabled" if is_enabled(d) else "disabled", d.replace(HOME, "~", 1)))
    return 0


def systemctl(*args):
    log("$ systemctl --user " + " ".join(args))
    return subprocess.call(["systemctl", "--user"] + list(args))


def cmd_install():
    os.makedirs(os.path.dirname(INSTALLED_SCRIPT), exist_ok=True)
    os.makedirs(os.path.dirname(INSTALLED_UNIT), exist_ok=True)
    shutil.copyfile(os.path.abspath(__file__), INSTALLED_SCRIPT)
    os.chmod(INSTALLED_SCRIPT, 0o755)
    shutil.copyfile(os.path.join(HERE, UNIT), INSTALLED_UNIT)
    log("✓ %s\n✓ %s" % (INSTALLED_SCRIPT, INSTALLED_UNIT))
    if systemctl("daemon-reload") or systemctl("enable", "--now", UNIT) or systemctl("restart", UNIT):
        return 1
    log("Logs: journalctl --user -u %s -f" % UNIT)
    return 0


def cmd_uninstall():
    if os.path.exists(INSTALLED_UNIT):
        systemctl("disable", "--now", UNIT)  # SIGTERM -> the loop re-enables the skills
    apply(True)  # in case the unit wasn't running
    for path in (INSTALLED_UNIT, INSTALLED_SCRIPT):
        if os.path.exists(path):
            os.remove(path)
            log("✗ %s" % path)
    systemctl("daemon-reload")
    return 0


def main(argv):
    commands = {"run": cmd_run, "status": cmd_status, "install": cmd_install, "uninstall": cmd_uninstall}
    if len(argv) != 1 or argv[0] not in commands:
        sys.stderr.write(__doc__)
        return 1
    return commands[argv[0]]()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
