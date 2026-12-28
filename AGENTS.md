# AGENTS.md

Soundscape Android — concise architecture map for coding agents.

## Build & checks

- `make check` (unit tests + `lintDebug`) before every commit.
- `make lint`, `make test`, `make build` each map to a single Gradle task.
- Gradle runs with `--no-daemon` in all Makefile targets.

## Layout

`app/src/main/java/io/github/novakr12/soundscape/`

- `PlaybackService` — Media3 `ExoPlayer` foreground service; owns the player,
  notification/audio-focus lifecycle, and the DSP pipeline the audio graph
  runs through.
- `Equalizer` — `EqualizerAudioProcessor`, a custom Media3 `AudioProcessor`
  implementing the 10-band biquad EQ (per-band gain/frequency/Q applied on the
  render path).
- `AudioOutputEq` — tracks the current audio output (speaker, wired,
  Bluetooth, USB) and auto-switches EQ presets when the output changes.
- `Settings` — SharedPreferences-backed persistence for EQ state, presets,
  playback options, and UI preferences; single source of truth for defaults.
- `PagePlayer` & `PlayerActivity` — WebView shell hosting the `soundscape` web
  player plus the native bridge that exposes playback/EQ control to JS.

## Invariants

- minSdk is 26: guard every API 28+ and API 31+ constant or call behind
  `Build.VERSION.SDK_INT` checks so `lintDebug` stays clean (no `NewApi`
  suppression without a real guard).
- Keep the JS↔native bridge backwards-compatible with the `soundscape` web
  app: additive changes only, never rename or remove existing bridge methods,
  and keep payload field names stable.
- Keep DSP code allocation-free and free of logging on the audio render path.
- SharedPreferences keys are an on-device contract — don't rename them without
  a migration that reads the old key.
- Run `make check` before commits; don't leave lint warnings behind.
