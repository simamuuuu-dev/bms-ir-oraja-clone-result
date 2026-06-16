# Legal and Source Notes

This add-on is distributed under GNU GPL v3. See `LICENSE.txt`.

The public package does not include `beatoraja.jar`, LR2oraja jars, EndlessDream jars, or extracted upstream class files. Users must provide their own supported jars.

The runner jar in `runners/` is built from the corresponding source included in this add-on directory:

```text
source/headless-runner/src
```

This package does not use javaagent injection, process memory analysis, OS input monitoring, or hidden replay slots.
