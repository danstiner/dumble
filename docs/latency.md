# Latency check

`scripts/latency-check` runs Dumble's adb-only latency check on a device: it starts a throwaway
Murmur in Docker, points the device at it, launches the check, prints its report from logcat and
removes the container. Needs adb, Docker and openssl. Exit 0 only for `result = ok`, 1 for any
other result, 2 when the check could not run (no device, not installed, no latency check in the
install, no results in 120 s).

```
scripts/latency-check [--usb | --lan [--tcp]] [--host <address>] [-s <serial>] [--package <id>]
```

With more than one device attached, name one with `-s` or `ANDROID_SERIAL`. The screen must be on
and unlocked. The script grants the package the microphone permission (and the local network
permission for `--lan`) and leaves it granted. It installs nothing and changes no setting. While
it runs, `--usb` holds an `adb reverse` of port 64739, and the check takes the speaker and turns
capture's effects off; the check's page stays on screen afterwards. `LatencySessions` builds the
check's session from the app's `SessionParts`, with its own state and certificate pins. It shares
the platform call and the one microphone with the app, so a check runs only while the app has no
connection, and a user's session starting ends it.

| Flag | What it measures |
|---|---|
| `--usb` (default) | `adb reverse` to the computer. TCP only, so voice takes the TCP tunnel. Steady, needs no shared network; the one to compare builds with. |
| `--lan` | The computer's LAN address: the real UDP path over Wi-Fi, with its latency and jitter. Needs port 64739 open for TCP and UDP. |
| `--lan --tcp` | Publishes only TCP, so voice falls back to the tunnel over the same Wi-Fi. Against `--lan` it isolates what UDP buys. |

`--lan` finds the computer's LAN address itself (`en0` on macOS, the default route on Linux);
`--host <address>` overrides it, e.g. with a VPN or Ethernet.

Docker Desktop forwards ports through its own proxy; the round trip includes that hop.

## What a run does

A run takes about 32 s after it connects, and the search for the probes follows. It sends a warm
spurt, then twenty probe spurts 1.5 s apart, to the server's loopback; the return plays through
the speaker and capture listens for it. Per probe:

- t0: the packet carrying the probe's onset is sent.
- t1: it comes back as our own session's audio, matched by frame number.
- t2: the onset leaves capture.

A probe is *returned* when its onset packet came back, and *detected* when it returned and
capture's slice for it holds a match no earlier than the probe's t1. A slice runs from its probe's
t0 to the next probe's, and the last probe's to the close of capture's gate. A run is `ok` when
more than half of the probes sent were detected.

The check's page logs the whole report as one logcat entry under the tag `LatencyCheck`, whose
first row is `result = ...`; the script prints the last report logged since it launched the
check. Each per-probe figure is printed as its median, with `.min` and `.max` rows beside it: one
probe's spread from run to run is larger than the changes the check has to judge. Durations are
in ms.

## What it prints

| Row | Meaning |
|---|---|
| `result` | `ok`, `not_detected` (half or fewer of the probes were detected), `failed` or `refused` |
| `reason`, `likely_cause` | Why, when not `ok`; `likely_cause` only for `not_detected`. See below |
| `device.*` | The phone's model and Android version |
| `route` | The audio route the probe played through |
| `voice_path` | `udp`, `tcp` (the tunnel) or `mixed`, from the path at each probe's t0 |
| `voice_call_volume` | The voice-call volume, out of its maximum |
| `capture.frames_per_burst` | Capture's burst size, in frames |
| `effects`, `effects_off` | The capture effects found, and whether all were turned off |
| `probes.sent`, `.returned`, `.detected` | The probes sent, those that came back, and those detected |
| `end_to_end` | t2 − t0: both network legs, the jitter buffer, playout, speaker, air, microphone and capture, each once. Mouth to ear between two such phones through this server, plus the air between speaker and microphone. Over the detected probes |
| `network.round_trip` | t1 − t0: the onset's packet to Murmur and back. Over the returned probes |
| `network.ping` | Dumble's own ping on the leg carrying voice, for comparison. With `mixed`, it is the last probe's leg |
| `loop.phone` | t2 − t1: playout, speaker, air, microphone and capture. Over the detected probes |
| `receive.jitter_buffer` | What playout held ahead of the probe's packet when it arrived. Over the returned probes |
| `loop.phone_less_jitter_buffer` | `loop.phone` less the jitter buffer, per probe. Over the detected probes |
| `receive.gate.last_probe` | The depth a spurt waits for before it plays: the jitter estimator's target plus the output stream's write-ahead, read as the last probe's spurt ends. No other row subtracts it. When `receive.jitter_buffer` is past it by more than a packet plus an output callback, more arrived together than the gate asked for: usually a burst the network held. Above 220 ms the onset arrives while the gate is still shut, and `receive.jitter_buffer` reads low by the difference |
| `receive.catch_up_packets.last_probe` | Packets playout dropped to catch up after a stall, in the last probe's spurt. Above zero, that probe may have waited less than its jitter buffer says |
| `receive.codec_delay` | Opus's own delay, encoder to decoder |
| `receive.audio_output` | The output stream's latency, from Oboe |
| `send.input_buffer` | The input stream's latency, from Oboe |
| `send.encode` | One packet's duration plus the mean encode time |
| `unaccounted` | `loop.phone_less_jitter_buffer` less the codec delay, audio output, input buffer and encode, per probe: what Dumble cannot read. Those four are one reading each for the whole run, so the row moves with them. Over the detected probes |
| `detection.peak`, `detection.next_peak` | Per probe, in order, the probe's match in capture and the best other, `-` when capture produced nothing for it. A match needs the first at least 0.1 and at least 5 times the second |

`.min`, `.max` follow every row with a median: `end_to_end`, `network.round_trip`, `loop.phone`,
`receive.jitter_buffer`, `loop.phone_less_jitter_buffer`, `unaccounted`. A row whose figure is
unknown is left out.

A `refused` or `failed` report holds only `result`, `reason` and `device.*`.

- `refused`: the app has a connection open or is asking about a server's certificate, we are
  muted or suppressed on the server, or the launch's host, port or fingerprint is missing or bad.
- `failed`: the connection, speaker route or capture did not come up or changed during the check,
  the server's certificate did not match the fingerprint, our user did not appear on the server, a
  call took the microphone, a probe could not be encoded or sent, or no probe came back.

When `result` is `not_detected`, `likely_cause` is one of:

| Text | Points at |
|---|---|
| `capture produced no packets` | Capture produced nothing in any probe's slice: the microphone is not delivering |
| `only N of M probes came back from the server` | The network or the server lost at least as many probes as the room did |
| `volume, background noise, or an echo canceller in the audio hardware`, with `, or effects still on` when the effects were not all turned off | Probes came back and capture did not hear them |

## Comparing two builds

Compare `loop.phone_less_jitter_buffer`, not `loop.phone`: the jitter buffer's wait follows how
packets arrive, so it differs between modes and from run to run. `unaccounted` is that figure less
four single readings, so a difference in it alone may be one reading. `end_to_end` is the delay a
listener hears, and moves with the network and the jitter buffer. Compare debug with debug or
release with release: a debug build's own C++ is unoptimised. One run's medians are over the
probes detected, twenty at most. A second run of the same build shows whether anything constant
for a whole run, such as how the audio streams opened, moves the figures.

## Limits

- A probe heard more than about 1.25 s after it was sent may go undetected: its chirp runs past
  its slice. Past 1.5 s it falls in the next probe's slice, where it spoils that probe or, when
  the phone loop is steadily past 1.5 s, is taken for it.
- The `.last_probe` rows cover the last probe whose spurt played.
- Every probe opens a new spurt, so `receive.jitter_buffer` is a spurt's opening depth, not the
  depth mid-sentence.
- Capture runs push-to-talk, so voice detection is not in the measured path.
- An emulator's microphone may be the computer's, so a check there can return `ok` or
  `not_detected`; neither describes a phone.

The probe's level is `kProbePeak` in `core/LatencyPackets.h` (about -26 dBFS). `detection.peak`
against `detection.next_peak` shows how far each match stood above the next best.

## Testing beside your own app

The script tests whatever `--package` names (default `me.danielstiner.dumble`). To leave your own
app and its data alone on a personal phone, build a copy with a local `applicationIdSuffix`
(`.latencytest`) in `app/build.gradle.kts`, uncommitted, and install it by hand:

```
./gradlew :app:assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
scripts/latency-check --package me.danielstiner.dumble.latencytest
```

Never use Gradle `install…` or `connected…` tasks for this: they install on every attached device
and can replace or uninstall your own app. A debug build is signed with a different key, so
installing it over the release app needs its data wiped; the suffix avoids that. The script
refuses a package without the latency check. The copy cannot see your own Dumble's connection,
so it does not refuse while that app is in a call: disconnect there first. The launch always names
the full class `me.danielstiner.dumble.ui.latency.LatencyCheckActivity`, which the suffix does not
change.
