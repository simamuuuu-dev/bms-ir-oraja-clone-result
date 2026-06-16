# NOTICE

This project is not an official beatoraja, LR2oraja, LR2oraja-EndlessDream, or BMS-IR project.

## Upstream projects

This tool is designed to work with user-provided copies of the following GPL-licensed projects:

- beatoraja: https://github.com/exch-bms2/beatoraja
- LR2oraja: https://github.com/wcko87/lr2oraja
- LR2oraja-EndlessDream: https://github.com/seraxis/lr2oraja-endlessdream

The public package does not include `beatoraja.jar`, LR2oraja jars, EndlessDream jars, or extracted upstream class files.

## Runner source

`beatoraja/mnir_public_v1/runners/oraja-headless-fast-preflight.jar` is built from the source in `beatoraja/mnir_public_v1/source/headless-runner/src`.

The runner links against a user-provided `beatoraja.jar` at compile time and runtime. Because beatoraja and the related forks are GPL-licensed, this project is distributed under GNU GPL v3 and includes the corresponding runner source and build script.

## Runtime behavior

The public-v1 package:

- reads a normal replay slot file selected by the user
- starts LR2oraja / EndlessDream using the user's selected startup bat
- runs a separate headless beatoraja/oraja clone calculation after replay save
- labels generated results as clone results, not actual play results

The public-v1 package does not:

- inject a javaagent into the running player
- read process memory
- monitor OS input
- create or use a hidden replay slot
- overwrite actual play scores

## No warranty

This software is provided without warranty under the terms of GNU GPL v3.
