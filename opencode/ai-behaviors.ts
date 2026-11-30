// ai-behaviors for opencode: puts the behaviors your #hashtags name in front of
// your prompt, and keeps them active for the session until new hashtags replace
// them. Resolution happens in babashka (src/ai_behaviors/session.clj); this file
// only carries the prompt there and the result back.
//
// Installed as a symlink by ./opencode-install; the repo is found through it.
//
// When bb is missing, fails or takes longer than BB_TIMEOUT_MS, the prompt is
// not sent: an error toast says why, your text goes back into the input box,
// and the hook throws (opencode then refuses the prompt).
//
// bb marks what it injects as <ai-behaviors>…</ai-behaviors> and ignores such
// blocks when parsing. Text that comes back with a block in it (after /undo)
// has the old block replaced, not stacked.

import type { Plugin } from "@opencode-ai/plugin"
import { realpathSync } from "node:fs"
import { homedir } from "node:os"
import { dirname, join } from "node:path"

const REPO_DIR = dirname(dirname(realpathSync(import.meta.path)))
// Next to opencode's own config, which follows XDG_CONFIG_HOME.
const STATE_DIR = join(process.env.XDG_CONFIG_HOME || join(homedir(), ".config"), "opencode", ".behaviors")
const BB_TIMEOUT_MS = 15_000
// Same pattern as `injection-block` in src/ai_behaviors/session.clj.
const INJECTION_BLOCK = /<ai-behaviors>\r?\n[\s\S]*?\r?\n<\/ai-behaviors>(?:\r?\n)*/g

type Injection = { ok: true; text: string } | { ok: false; reason: string }

type TypedPart = { type: "text"; text: string; synthetic?: boolean }

function isTypedText(part: { type: string }): part is TypedPart {
  return part.type === "text" && !(part as TypedPart).synthetic
}

async function injectionFor(request: { prompt: string; session_id: string; cwd: string }): Promise<Injection> {
  let proc: ReturnType<typeof Bun.spawn>
  try {
    proc = Bun.spawn(["bb", "-cp", join(REPO_DIR, "src"), "-m", "ai-behaviors.session", STATE_DIR], {
      cwd: request.cwd,
      stdin: new Blob([JSON.stringify(request)]),
      stdout: "pipe",
      stderr: "pipe",
    })
  } catch {
    return { ok: false, reason: "bb not found on PATH" }
  }
  // Race the deadline against bb finishing, rather than kill and keep reading:
  // a child that inherited bb's pipes would hold the reads open past it.
  let timer: ReturnType<typeof setTimeout> | undefined
  const deadline = new Promise<"timeout">((resolve) => {
    timer = setTimeout(() => resolve("timeout"), BB_TIMEOUT_MS)
  })
  const finished = Promise.all([
    new Response(proc.stdout as ReadableStream).text(),
    new Response(proc.stderr as ReadableStream).text(),
    proc.exited,
  ])
  const outcome = await Promise.race([finished, deadline])
  clearTimeout(timer)
  if (outcome === "timeout") {
    proc.kill()
    return { ok: false, reason: `bb timed out after ${BB_TIMEOUT_MS / 1000} s` }
  }
  const [text, err, exitCode] = outcome
  if (exitCode !== 0) return { ok: false, reason: err.trim().split("\n")[0] || `bb exited with ${exitCode}` }
  return { ok: true, text }
}

// Installed both globally and per project, opencode loads two copies (it
// dedupes plugins by exact file path) and hands both the same output object
// for a message. The first copy to see it handles the message; the others skip
// it, so bb runs once and a refusal can't follow a success. Keyed by the
// message, not the process, so reloaded instances are unaffected.
const handledMessages = ((globalThis as { __aiBehaviorsHandled?: WeakSet<object> }).__aiBehaviorsHandled ??=
  new WeakSet<object>())

export const AiBehaviors: Plugin = async ({ client, directory }) => ({
  "chat.message": async (input, output) => {
    if (handledMessages.has(output)) return
    handledMessages.add(output)
    const typed = output.parts.filter(isTypedText)
    if (typed.length === 0) return
    const prompt = typed.map((part) => part.text).join("\n")

    const injection = await injectionFor({ prompt, session_id: input.sessionID, cwd: directory })
    if (injection.ok) {
      for (const part of typed) part.text = part.text.replace(INJECTION_BLOCK, "")
      if (injection.text) typed[0].text = `${injection.text}\n\n${typed[0].text}`
      return
    }

    await client.tui
      .showToast({ body: { title: "ai-behaviors", message: `${injection.reason}. Prompt not sent.`, variant: "error" } })
      .catch(() => {})
    await client.tui.appendPrompt({ body: { text: prompt } }).catch(() => {})
    throw new Error(`ai-behaviors: ${injection.reason}`)
  },
})
