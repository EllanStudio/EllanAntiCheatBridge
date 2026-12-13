# EllanAntiCheatBridge

EllanAntiCheatBridge is a cross-server anti-cheat alert bridge for Vulcan and
GrimAC on Paper networks.

It captures anti-cheat violations on backend servers, normalizes them into a
single protocol, sends them through a Velocity plugin message channel, and
broadcasts them to staff on every backend server.

## Features

- Vulcan `VulcanPostFlagEvent` and `VulcanPunishEvent` support.
- GrimAC `FlagEvent` support through the official event bus.
- MinerTrack `minertrack notify` and `mtrack notify` forwarding.
- Cross-server delivery through Velocity.
- Per-player `/ellanac alerts` toggle.
- Permission-based alert visibility.
- Configurable source filters, minimum VL, ignored checks and deduplication.
- Rate limiting and packet validation on the proxy.
- No bundled Vulcan or GrimAC binary dependencies.
- Kick guard: keeps players online when Vulcan disconnects them because of its
  confirmation-packet conflict with GrimAC (see below).

## Modules

| Module | Output | Install on |
|---|---|---|
| `paper` | `EllanAntiCheatBridge-Paper-1.0.0.jar` | Spawn, Survival, Redstone, Test |
| `velocity` | `EllanAntiCheatBridge-Velocity-1.0.0.jar` | Velocity |

## Requirements

- Java 25
- Paper 26.2 or compatible fork
- Velocity 3.4 or newer
- Vulcan and/or GrimAC on the backend servers

## Installation

1. Put the Paper JAR into the `plugins` directory of every backend server that
   runs Vulcan or GrimAC.
2. Put the Velocity JAR into the Velocity `plugins` directory.
3. Start the proxy and backend servers once.
4. Configure `plugins/EllanAntiCheatBridge/config.yml` on each backend.
5. Configure `plugins/ellan-anticheat-bridge/config.properties` on Velocity.
6. Give staff `ellan.anticheat.notify`.

The default Paper configuration does not display alerts locally. The Velocity
plugin broadcasts the normalized alert back to every backend, including the
source server, so staff receive one unified alert regardless of where they are
playing.

If native Vulcan/Grim alerts are still visible to staff, either disable the
native alert permission on the matching groups or tolerate the duplicate local
alert.

## Commands

### Backend

```text
/ellanac alerts
/ellanac status
/ellanac reload
/ellanac test
/ellanac kickguard status
/ellanac kickguard cancel|log
/ellanac kickguard test [player]
```

`/ellanac reload` reloads both `config.yml` and `messages.yml` without restarting
the backend.

`/ellanac kickguard cancel|log` switches the kick guard at runtime: `cancel`
keeps players online, `log` only records what would have been cancelled.

### Velocity

```text
/ellanac status
/ellanac reload
/ellanac test
```

## Permissions

```text
ellan.anticheat.notify
ellan.anticheat.admin
```

## Paper Configuration

```yaml
server-name: auto
permission: ellan.anticheat.notify

# false when using the Velocity bridge, otherwise the source server can
# receive both its native alert and the bridged alert
display-locally: false
forward-to-proxy: true

filters:
  minimum-vl: 1.0
  ignored-checks: []

sources:
  vulcan: true
  vulcan-punishments: true
  grim: true
  minertrack: true

minertrack:
  cancel-local-message: true

network:
  dedupe-millis: 350
```

## Building

```bash
./gradlew clean build
```

On Windows:

```powershell
.\gradlew.bat clean build
```

Build outputs:

```text
paper/build/libs/EllanAntiCheatBridge-Paper-1.0.0.jar
velocity/build/libs/EllanAntiCheatBridge-Velocity-1.0.0.jar
```

## Compatibility Notes

Vulcan and GrimAC can both observe transaction packets. Vulcan's
`connection.other-anticheat-support` setting must be enabled when another
packet-based anti-cheat is installed.

Vulcan's confirmation handling is still not fully compatible with GrimAC: even
with separate transaction ID ranges, GrimAC cancels some confirmation packets,
Vulcan then sees an out-of-order reply and disconnects the player with a fake
`Internal Exception: io.netty.handler.timeout.ReadTimeoutException`. Vulcan
hardcodes those kicks and offers no configuration switch, so the backend module
ships a kick guard: it listens for `PlayerKickEvent`, and when the reason
matches a configured pattern it cancels the event. Paper aborts the disconnect
when the event is cancelled, so the player stays online while Vulcan keeps
checking them.

```yaml
kick-guard:
  enabled: true
  mode: cancel            # cancel | log
  patterns:
    - "Internal Exception: io.netty.handler.timeout.ReadTimeoutException"
  log-file: true          # plugins/EllanAntiCheatBridge/kick-guard.log
  report-to-staff: true   # forwards a "KickGuard / ConnectionGuard" alert
  notify-player: false
  notify-message: "<gray>反作弊连接校验出现抖动，已自动为你保持连接。</gray>"
```

Only matching reasons are touched, so staff kicks, bans and native anti-cheat
punishments are unaffected. Roll back instantly with
`/ellanac kickguard log`, or remove the section to disable the guard.

The plugin uses reflection for Vulcan and GrimAC integration so the repository
does not redistribute proprietary Vulcan binaries. GrimAC integration follows
its public event bus API.

## License

MIT
