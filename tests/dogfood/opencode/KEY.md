# Dogfood key: the opencode plugin

A manual run of `opencode/ai-behaviors.ts` against a real opencode.
Rerun it after upgrading opencode. Last passed on opencode 1.19.6.
Each run needs a model; any cheap one does (e.g. `-m openrouter/anthropic/claude-haiku-4.5`).

## Setup

A scratch git repo holding one project-local behavior whose effect is easy to see:

```
mkdir -p /tmp/ab-oc/.ai-behaviors/spikemark && cd /tmp/ab-oc && git init -q
printf '# #spikemark — Spikemark\nBegin every reply with the exact token PINEAPPLE-7.\nspikemark :: reply starts with PINEAPPLE-7    -- HARD CONSTRAINT\n' \
  > .ai-behaviors/spikemark/prompt.md
```

## Run 1: per-project install (spec 2.5, 3.2)

`<repo>/opencode-install --project /tmp/ab-oc`

- I1: `/tmp/ab-oc/.opencode/plugins/ai-behaviors.ts` is a symlink to `<repo>/opencode/ai-behaviors.ts`.
- I2: `grep '^import' <repo>/opencode/ai-behaviors.ts` shows only `import type` lines and `node:` modules. (opencode itself installs `@opencode-ai/plugin` into `.opencode/node_modules` on the first run, so its presence says nothing about the plugin. Let that first run finish: one killed during the install makes the next run wait about a minute.)

## Run 2: injection and stickiness, headless (spec 2.1–2.3, 1.3, 1.6)

```
opencode run 'What is 2+2?' '#spikemark'
SID=$(opencode session list --format json | jq -r '.[0].id')
opencode run --session $SID 'And 3+3?'
```

- S1: the first reply starts with PINEAPPLE-7.
- S2: `~/.config/opencode/.behaviors/$SID` holds `#spikemark`.
- S3: the second reply starts with PINEAPPLE-7 too.
- S4: in `opencode export $SID`, the first user message begins `<ai-behaviors>` then `<behavior-modifiers>`, the second `<ai-behaviors>` then `Active: #spikemark. HARD CONSTRAINTs in force:`.

## Run 3: refusal and #CLEAR, headless (spec 1.4, 2.4)

```
opencode run --session $SID '#CLEAR' '#spikemark'; echo $?
opencode run --session $SID '#CLEAR'
opencode run --session $SID 'Say hi'
```

- R1: the first command exits 1 and the session gains no user message (count them in `opencode export $SID`).
- R2: after the second, `~/.config/opencode/.behaviors/$SID` is gone.
- R3: the third reply doesn't start with PINEAPPLE-7, and its user message in the export is just `Say hi`.

## Run 4: refusal in the TUI (spec 2.4)

Start `opencode` in `/tmp/ab-oc` and type `#CLEAR #spikemark please`.

- T1: a toast appears: the plugin's "ai-behaviors: Conflict: …" or opencode's "Failed to send prompt", which replaces it.
- T2: the input box holds `#CLEAR #spikemark please`, once.
- T3: the session shows no new message, and no model call was made.

Then quit, and start it with `bb` off PATH (`env PATH=$(dirname $(which opencode)):/usr/bin:/bin opencode`). Type `hello`.

- T4: same as T1–T3, with "bb not found on PATH".

## Run 5: #EXPLAIN in the TUI (spec 1.5)

In a fresh TUI session: `#spikemark`, then `#EXPLAIN`.

- E1: the second reply explains spikemark (Will do / Won't do …), rather than just starting with PINEAPPLE-7.
- E2: `~/.config/opencode/.behaviors/<session id>` still holds `#spikemark`.

## Run 6: undo and resubmit in the TUI

In a fresh TUI session: `review this #spikemark`, then `/undo`, then press Enter on the restored text.

- U1: the restored text starts with the `<ai-behaviors>` block.
- U2: after resubmitting, the saved message holds one `<ai-behaviors>` block, and `~/.config/opencode/.behaviors/<session id>` still holds only `#spikemark`.

## Run 7: global install and uninstall (spec 3.1, 3.3, 3.4)

```
<repo>/opencode-uninstall --project /tmp/ab-oc
<repo>/opencode-install
```

- G1: run 2's first command, in `/tmp/ab-oc`, still starts with PINEAPPLE-7 (the plugin loads from `~/.config/opencode/plugins/`).
- G2: `<repo>/opencode-uninstall` removes only `~/.config/opencode/plugins/ai-behaviors.ts`; other plugins there stay.
- G3: `env PATH=/usr/bin:/bin bash <repo>/opencode-install` prints the bb warning.
- G4: with both the global and the per-project link in place, run 2's first message still holds one `<ai-behaviors>` block, and bb runs once per prompt. To count bb runs, put a logging wrapper first on PATH, then run run 2's first command with `env PATH=/tmp/ab-bb:$PATH`; `/tmp/ab-bb.log` gets one line per prompt:

  ```
  mkdir -p /tmp/ab-bb && printf '#!/bin/sh\necho call >> /tmp/ab-bb.log\nexec %s "$@"\n' "$(command -v bb)" > /tmp/ab-bb/bb && chmod +x /tmp/ab-bb/bb
  ```
- G5: with a real file at `~/.config/opencode/plugins/ai-behaviors.ts`, `<repo>/opencode-install` refuses, exits 1, and leaves the file alone.
