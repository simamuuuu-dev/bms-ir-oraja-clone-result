# headless-runner

This directory contains the corresponding source for:

```text
mnir_public_v1/runners/oraja-headless-fast-preflight.jar
```

The public-v1 runner contains only `org.oraja.headlessprobe.*` classes. It does not bundle beatoraja, LR2oraja, or EndlessDream classes.

## Build

Run from the beatoraja folder after extracting the release zip:

```powershell
powershell -ExecutionPolicy Bypass -File .\mnir_public_v1\source\headless-runner\build_headless_runner.ps1 -BeatorajaHome D:\beatoraja
```

`-BeatorajaHome` must point to a local beatoraja installation that contains:

- `beatoraja.jar`
- `jdk\bin\javac.exe`
- `jdk\bin\jar.exe`

The runner is built with `--release 21` and must remain compatible with Java 21 (`class file major version 65`).

The output jar is written to:

```text
mnir_public_v1/runners/oraja-headless-fast-preflight.jar
```

## Scope

The public-v1 runner is replay-slot based. It does not implement javaagent capture, process memory reads, or OS input monitoring.
