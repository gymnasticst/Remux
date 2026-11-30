#!/usr/bin/env node
// TERMAI_RETOOLS_MANAGED_V1 rtools-agent 0.1.0 (generated; do not edit)

// ../../home/claude/rtools-agent/src/main.mjs
import { readFileSync } from "node:fs";
import { performance } from "node:perf_hooks";

// ../../home/claude/rtools-agent/src/engine.mjs
import { OpenCode } from "@opencode/sdk";
async function createEngine({ cwd = process.cwd(), configJson: configJson2, model, log } = {}) {
  const base = configJson2 ? JSON.parse(configJson2) : {};
  const config = {
    ...base,
    agents: {
      ...base.agents ?? {},
      build: {
        ...base.agents?.build ?? {},
        permissions: [{ action: "*", resource: "*", effect: "ask" }]
      }
    }
  };
  const oc = await OpenCode.create({
    config: { content: JSON.stringify(config) },
    log: { level: "error", emit: log ?? (() => {
    }) }
  });
  const location = { directory: cwd };
  const listeners = /* @__PURE__ */ new Set();
  const ac = new AbortController();
  let closed = false;
  const pump = (async () => {
    try {
      for await (const ev of oc.events.subscribe({}, { signal: ac.signal })) {
        for (const l of listeners) l(ev);
      }
    } catch (e) {
      if (!ac.signal.aborted) for (const l of listeners) l({ type: "engine.error", data: { message: String(e?.message ?? e) } });
    }
  })();
  let session = null;
  async function pickModel() {
    if (model) {
      const [providerID, ...rest] = model.split("/");
      return { providerID, id: rest.join("/") };
    }
    const providers = (await oc.provider.list({ location })).data;
    const models = (await oc.model.list({ location })).data;
    const order = [...providers].sort((a, b) => Number(a.id === "opencode") - Number(b.id === "opencode"));
    for (const p of order) {
      const m = models.find((x) => x.providerID === p.id);
      if (m) return { providerID: p.id, id: m.modelID ?? m.id };
    }
    return null;
  }
  return {
    oc,
    location,
    get session() {
      return session;
    },
    on(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    async newSession() {
      session = await oc.sessions.create({ location });
      const m = await pickModel();
      if (m) await oc.sessions.switchModel({ sessionID: session.id, model: m });
      this.model = m;
      return session;
    },
    model: null,
    send(text) {
      return oc.sessions.prompt({ sessionID: session.id, text });
    },
    interrupt() {
      return session ? oc.sessions.interrupt({ sessionID: session.id }) : void 0;
    },
    compact() {
      return oc.sessions.compact({ sessionID: session.id });
    },
    reply(requestID, decision, message) {
      return oc.permission.reply({ sessionID: session.id, requestID, decision, message });
    },
    async close() {
      if (closed) return;
      closed = true;
      ac.abort();
      const wait = (ms) => new Promise((r) => setTimeout(r, ms));
      await Promise.race([pump.catch(() => {
      }), wait(500)]);
      await Promise.race([oc.close().catch(() => {
      }), wait(3e3)]);
    }
  };
}

// ../../home/claude/rtools-agent/src/ansi.mjs
var ESC = "\x1B[";
var CSI = (s) => ESC + s;
var RESET = CSI("0m");
var env = typeof process !== "undefined" ? process.env : {};
var COLOR_MODE = env.NO_COLOR ? "none" : env.RTOOLS_COLORS === "256" ? "256" : env.COLORTERM === "truecolor" || env.COLORTERM === "24bit" || env.RTOOLS_COLORS === "truecolor" ? "truecolor" : "256";
var to256 = (r, g, b) => {
  if (r === g && g === b) {
    if (r < 8) return 16;
    if (r > 248) return 231;
    return Math.round((r - 8) / 247 * 24) + 232;
  }
  const q = (v) => Math.round(v / 255 * 5);
  return 16 + 36 * q(r) + 6 * q(g) + q(b);
};
function fg(rgb) {
  const [r, g, b] = rgb;
  if (COLOR_MODE === "none") return "";
  return COLOR_MODE === "truecolor" ? CSI(`38;2;${r};${g};${b}m`) : CSI(`38;5;${to256(r, g, b)}m`);
}
function bg(rgb) {
  const [r, g, b] = rgb;
  if (COLOR_MODE === "none") return "";
  return COLOR_MODE === "truecolor" ? CSI(`48;2;${r};${g};${b}m`) : CSI(`48;5;${to256(r, g, b)}m`);
}
var bold = (s) => COLOR_MODE === "none" ? s : CSI("1m") + s + CSI("22m");
var dim = (s) => COLOR_MODE === "none" ? s : CSI("2m") + s + CSI("22m");
var italic = (s) => COLOR_MODE === "none" ? s : CSI("3m") + s + CSI("23m");
var color = (rgb, s) => COLOR_MODE === "none" ? s : fg(rgb) + s + CSI("39m");
var lerp = (a, b, t) => a + (b - a) * t;
var mix = (c1, c2, t) => [0, 1, 2].map((i) => Math.round(lerp(c1[i], c2[i], Math.min(1, Math.max(0, t)))));
function sample(stops, t) {
  if (stops.length === 1) return stops[0];
  const x = Math.min(0.999999, Math.max(0, t)) * (stops.length - 1);
  const i = Math.floor(x);
  return mix(stops[i], stops[i + 1], x - i);
}
function gradient(text, stops, offset = 0) {
  if (COLOR_MODE === "none") return text;
  const chars = [...text];
  const n = Math.max(1, chars.length - 1);
  let out = "";
  chars.forEach((ch, i) => {
    out += fg(sample(stops, ((i / n + offset) % 1 + 1) % 1)) + ch;
  });
  return out + CSI("39m");
}
var ANSI_RE = /\x1b\[[0-9;?]*[ -/]*[@-~]/g;
var strip = (s) => s.replace(ANSI_RE, "");
function cw(cp) {
  if (cp === 0 || cp < 32 || cp >= 127 && cp < 160) return 0;
  if (cp >= 768 && cp <= 879 || cp >= 8203 && cp <= 8207 || cp >= 65024 && cp <= 65039) return 0;
  if (cp >= 4352 && cp <= 4447 || cp >= 11904 && cp <= 42191 || cp >= 44032 && cp <= 55203 || cp >= 63744 && cp <= 64255 || cp >= 65072 && cp <= 65135 || cp >= 65280 && cp <= 65376 || cp >= 65504 && cp <= 65510 || cp >= 127744 && cp <= 129791 || cp >= 131072 && cp <= 262141)
    return 2;
  return 1;
}
function vlen(s) {
  let n = 0;
  for (const ch of strip(s)) n += cw(ch.codePointAt(0));
  return n;
}
function padEnd(s, width) {
  const d = width - vlen(s);
  return d > 0 ? s + " ".repeat(d) : s;
}
function clip(s, width, ellipsis = "\u2026") {
  if (vlen(s) <= width) return s;
  const target = Math.max(0, width - vlen(ellipsis));
  let out = "";
  let n = 0;
  let i = 0;
  while (i < s.length) {
    ANSI_RE.lastIndex = 0;
    const m = ANSI_RE.exec(s.slice(i));
    if (m && m.index === 0) {
      out += m[0];
      i += m[0].length;
      continue;
    }
    const cp = s.codePointAt(i);
    const ch = String.fromCodePoint(cp);
    const w = cw(cp);
    if (n + w > target) break;
    out += ch;
    n += w;
    i += ch.length;
  }
  return out + RESET + ellipsis;
}
function wrap(text, width) {
  width = Math.max(1, width);
  const lines = [];
  for (const raw of text.split("\n")) {
    if (raw === "") {
      lines.push("");
      continue;
    }
    let line = "";
    let lw = 0;
    const flush = () => {
      lines.push(line.replace(/ +$/, ""));
      line = "";
      lw = 0;
    };
    for (const word of raw.split(/(?<= )/)) {
      let w = word;
      let ww = vlen(w);
      while (ww > width) {
        if (lw > 0) flush();
        let chunk = "";
        let cwid = 0;
        for (const ch of w) {
          const c = cw(ch.codePointAt(0));
          if (cwid + c > width) break;
          chunk += ch;
          cwid += c;
        }
        lines.push(chunk);
        w = w.slice(chunk.length);
        ww = vlen(w);
      }
      if (lw + vlen(w.replace(/ +$/, "")) > width && lw > 0) flush();
      line += w;
      lw += ww;
    }
    lines.push(line.replace(/ +$/, ""));
  }
  return lines;
}
var cursor = {
  hide: CSI("?25l"),
  show: CSI("?25h"),
  up: (n) => n > 0 ? CSI(`${n}A`) : "",
  col0: "\r",
  clearLine: CSI("2K"),
  clearDown: CSI("J")
};

// ../../home/claude/rtools-agent/src/anim.mjs
var SPINNERS = {
  braille: ["\u280B", "\u2819", "\u2839", "\u2838", "\u283C", "\u2834", "\u2826", "\u2827", "\u2807", "\u280F"],
  dots: ["\u28FE", "\u28FD", "\u28FB", "\u28BF", "\u287F", "\u28DF", "\u28EF", "\u28F7"],
  orbit: ["\u25DC", "\u25E0", "\u25DD", "\u25DE", "\u25E1", "\u25DF"],
  pulse: ["\xB7", "\u2022", "\u25CF", "\u2022"]
};
var spin = (t, kind = "braille", fps = 12) => {
  const f = SPINNERS[kind];
  return f[Math.floor(t / 1e3 * fps) % f.length];
};
var pulse = (t, period = 1600) => 0.5 - 0.5 * Math.cos(2 * Math.PI * t / period);
function shimmer(text, t, base, hi, { period = 1800, width = 6 } = {}) {
  if (COLOR_MODE === "none") return text;
  const chars = [...text];
  const n = chars.length;
  const head = t % period / period * (n + width * 2) - width;
  let out = "";
  chars.forEach((ch, i) => {
    const d = Math.abs(i - head);
    const k = d >= width ? 0 : Math.cos(d / width * (Math.PI / 2)) ** 2;
    out += fg(mix(base, hi, k)) + ch;
  });
  return out + CSI("39m");
}
var Reveal = class {
  constructor() {
    this.full = "";
    this.shown = 0;
    this._last = null;
  }
  push(s) {
    this.full += s;
  }
  set(s) {
    this.full = s;
    if (this.shown > s.length) this.shown = s.length;
  }
  get done() {
    return this.shown >= this.full.length;
  }
  get visible() {
    return this.full.slice(0, this.shown);
  }
  /** Вызывать каждый кадр с текущим временем (мс). */
  tick(now) {
    const dt = this._last != null ? Math.min(100, now - this._last) : 16;
    this._last = now;
    const backlog = this.full.length - this.shown;
    if (backlog <= 0) return;
    const rate = 90 + backlog * 6;
    this.shown = Math.min(this.full.length, this.shown + Math.max(1, Math.round(rate * dt / 1e3)));
  }
  flush() {
    this.shown = this.full.length;
  }
};

// ../../home/claude/rtools-agent/src/state.mjs
function createState({ mode = "ask", model = null, cwd = "" } = {}) {
  return {
    mode,
    model,
    cwd,
    running: false,
    startedAt: 0,
    items: [],
    perms: [],
    // очередь запросов разрешений: {id, action, resources, save, toolId, decision}
    usage: { input: 0, output: 0, reasoning: 0, cost: 0 },
    toolCount: 0,
    out: []
    // что уже можно печатать в scrollback (заполняет commit)
  };
}
var textOf = (content) => (Array.isArray(content) ? content : []).filter((c) => c && c.type === "text").map((c) => c.text).join("");
function findTool(st2, id) {
  return st2.items.find((i) => i.type === "tool" && i.id === id);
}
function lastOpen(st2, type) {
  for (let i = st2.items.length - 1; i >= 0; i--) if (st2.items[i].type === type && !st2.items[i].ended) return st2.items[i];
  return null;
}
function reduce(st2, ev, now) {
  const d = ev.data ?? {};
  switch (ev.type) {
    case "session.execution.started":
      st2.running = true;
      st2.startedAt = now;
      break;
    case "session.execution.succeeded":
      st2.running = false;
      finishAll(st2, now);
      break;
    case "session.execution.failed":
      st2.running = false;
      finishAll(st2, now);
      st2.out.push({ kind: "error", text: d.error?.message ?? d.message ?? "\u041E\u0448\u0438\u0431\u043A\u0430 \u0432\u044B\u043F\u043E\u043B\u043D\u0435\u043D\u0438\u044F" });
      break;
    case "session.execution.interrupted":
      st2.running = false;
      finishAll(st2, now);
      if (d.reason !== "shutdown") st2.out.push({ kind: "notice", text: "\u041F\u0440\u0435\u0440\u0432\u0430\u043D\u043E" });
      break;
    case "session.text.started":
      st2.items.push({ type: "text", reveal: new Reveal(), ended: false });
      break;
    case "session.text.delta": {
      const it = lastOpen(st2, "text") ?? (st2.items.push({ type: "text", reveal: new Reveal(), ended: false }), st2.items.at(-1));
      it.reveal.push(d.delta ?? "");
      break;
    }
    case "session.text.ended": {
      const it = lastOpen(st2, "text");
      if (it) {
        if (typeof d.text === "string") it.reveal.set(d.text);
        it.ended = true;
      }
      break;
    }
    case "session.reasoning.started":
      st2.items.push({ type: "reasoning", reveal: new Reveal(), ended: false });
      break;
    case "session.reasoning.delta": {
      const it = lastOpen(st2, "reasoning") ?? (st2.items.push({ type: "reasoning", reveal: new Reveal(), ended: false }), st2.items.at(-1));
      it.reveal.push(d.delta ?? "");
      break;
    }
    case "session.reasoning.ended": {
      const it = lastOpen(st2, "reasoning");
      if (it) {
        if (typeof d.text === "string") it.reveal.set(d.text);
        it.ended = true;
      }
      break;
    }
    case "session.tool.input.started":
      if (!findTool(st2, d.id)) st2.items.push({ type: "tool", id: d.id, name: d.name, input: null, status: "input", t0: now });
      break;
    case "session.tool.called": {
      let t = findTool(st2, d.id);
      if (!t) st2.items.push(t = { type: "tool", id: d.id, name: d.name ?? "tool", status: "running", t0: now });
      t.input = d.input;
      if (t.status === "input") t.status = "running";
      break;
    }
    case "session.tool.progress": {
      const t = findTool(st2, d.id);
      if (t) t.meta = { ...t.meta ?? {}, ...d.metadata ?? {} };
      break;
    }
    case "session.tool.success": {
      const t = findTool(st2, d.id);
      if (t) {
        t.status = "ok";
        t.t1 = now;
        t.output = textOf(d.content);
        t.meta = { ...t.meta ?? {}, ...d.metadata ?? {} };
      }
      st2.toolCount++;
      break;
    }
    case "session.tool.failed":
    case "session.tool.error": {
      const t = findTool(st2, d.id);
      if (t) {
        t.status = /^(aborted|permission)/.test(d.error?.type ?? "") ? "denied" : "error";
        t.t1 = now;
        t.error = d.error?.message ?? "\u043E\u0448\u0438\u0431\u043A\u0430";
      }
      break;
    }
    case "permission.asked":
      st2.perms.push({ id: d.id, action: d.action, resources: d.resources ?? [], save: d.save ?? [], metadata: d.metadata ?? null, toolId: d.source?.id, at: now });
      break;
    case "permission.replied":
      st2.perms = st2.perms.filter((p) => p.id !== d.requestID);
      break;
    case "session.usage.updated":
      if (d.tokens) {
        st2.usage.input = d.tokens.input ?? 0;
        st2.usage.output = d.tokens.output ?? 0;
        st2.usage.reasoning = d.tokens.reasoning ?? 0;
      }
      if (typeof d.cost === "number") st2.usage.cost = d.cost;
      break;
    case "engine.error":
      st2.out.push({ kind: "error", text: d.message });
      break;
    default:
      break;
  }
  commit(st2);
}
function finishAll(st2, now) {
  for (const it of st2.items) {
    if ((it.type === "text" || it.type === "reasoning") && !it.ended) it.ended = true;
    if (it.type === "tool" && (it.status === "running" || it.status === "input")) {
      it.status = "error";
      it.error = "\u043D\u0435 \u0437\u0430\u0432\u0435\u0440\u0448\u0435\u043D\u043E";
      it.t1 = now;
    }
  }
  commit(st2);
}
var itemDone = (it) => it.type === "tool" ? it.status !== "running" && it.status !== "input" : it.ended && it.reveal.done;
function commit(st2) {
  while (st2.items.length && itemDone(st2.items[0])) {
    const it = st2.items.shift();
    if (it.type === "text") {
      const text = it.reveal.full;
      if (text.trim()) st2.out.push({ kind: "assistant", text });
    } else if (it.type === "reasoning") {
      const text = it.reveal.full.trim();
      if (text) st2.out.push({ kind: "reasoning", text });
    } else {
      st2.out.push({ kind: "tool", tool: it });
    }
  }
}

// ../../home/claude/rtools-agent/src/policy.mjs
var MODES = {
  ask: "\u0441\u043F\u0440\u0430\u0448\u0438\u0432\u0430\u0442\u044C \u0432\u0441\u0451, \u043A\u0440\u043E\u043C\u0435 \u0447\u0442\u0435\u043D\u0438\u044F",
  safe: "\u0430\u0432\u0442\u043E: \u0447\u0442\u0435\u043D\u0438\u0435 \u0438 \u0431\u0435\u0437\u043E\u043F\u0430\u0441\u043D\u044B\u0435 \u043A\u043E\u043C\u0430\u043D\u0434\u044B",
  auto: "\u0430\u0432\u0442\u043E: \u0432\u0441\u0451, \u043A\u0440\u043E\u043C\u0435 \u0437\u0430\u043F\u0440\u0435\u0449\u0451\u043D\u043D\u043E\u0433\u043E"
};
var HARD_DENY = [
  /\brm\s+(-[a-z]*r[a-z]*f?|-[a-z]*f[a-z]*r?)\s+(--no-preserve-root\s+)?\/(\s|$|\*)/i,
  /\brm\s+-[a-z]*\s+.*\/(root|etc|usr|bin|sbin|lib|var|opt)(\/?\s|\/?$)/i,
  /\bmkfs(\.\w+)?\b/i,
  /\bdd\b[^|;&]*\bof=\/dev\/(sd|nvme|mmcblk|loop|block)/i,
  /:\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:/,
  // fork bomb
  />\s*\/dev\/(sd|nvme|mmcblk)/i,
  /\bchmod\s+-R\s+0?777\s+\/(\s|$)/i,
  /\b(curl|wget)\b[^|;&]*\|\s*(sudo\s+)?(ba|z|da)?sh\b/i
  // pipe-to-shell
];
var SAFE_SHELL = [
  /^(ls|pwd|whoami|id|uname|date|env|printenv|echo|cat|head|tail|wc|file|stat|du|df|which|type|grep|rg|find|tree|sort|uniq|cut|tr|basename|dirname|realpath|readlink|sha256sum|md5sum|strings|xxd|hexdump|readelf|objdump|nm)(\s|$)/,
  /^git\s+(status|log|diff|show|branch|rev-parse|ls-files|remote\s+-v)(\s|$)/,
  /^(apktool|jadx)\s+(--version|-v|--help|-h)(\s|$)/,
  /^rtools\s+(doctor|status|list)(\s|$)/,
  /^termai-retools\s+(status|doctor)(\s|$)/
];
var SHELL_META = /[;&|`$><\n]|\$\(/;
var SENSITIVE_WRITE = /(^|\/)(\.env(\..*)?|\.bashrc|\.bash_profile|\.profile|\.zshrc|authorized_keys|id_rsa|id_ed25519|sudoers|passwd|shadow|crontab|opencode\.json|AGENTS\.md)$|^\/etc\/|\/\.ssh\/|\.git\/(hooks|config)|\/sudoers\.d\//i;
var isWriteAction = (a) => a === "edit" || a === "write" || a === "patch";
var grantPattern = (p) => isWriteAction(p.action) ? p.resources?.[0] : p.save?.[0];
function isHardDenied(text) {
  return HARD_DENY.some((re) => re.test(text));
}
var UNSAFE_FLAGS = /\s-(exec|execdir|ok|okdir|delete|fprint\w*|fls)\b|\s(-o|--output)(\s|=)/;
function isSafeShell(cmd) {
  const c = cmd.trim();
  if (SHELL_META.test(c) || UNSAFE_FLAGS.test(c)) return false;
  return SAFE_SHELL.some((re) => re.test(c));
}
function decide(req, ctx) {
  const resources = req.resources ?? [];
  const joined = resources.join("\n");
  if (req.action === "shell" && resources.some(isHardDenied)) {
    return { decision: "deny", reason: "\u0437\u0430\u043F\u0440\u0435\u0449\u0451\u043D\u043D\u0430\u044F \u043A\u043E\u043C\u0430\u043D\u0434\u0430 (\u043F\u043E\u043B\u0438\u0442\u0438\u043A\u0430)" };
  }
  if (isWriteAction(req.action) && resources.some((r) => SENSITIVE_WRITE.test(r))) {
    return { decision: "ask", reason: "\u0447\u0443\u0432\u0441\u0442\u0432\u0438\u0442\u0435\u043B\u044C\u043D\u044B\u0439 \u0444\u0430\u0439\u043B" };
  }
  for (const r of resources) {
    for (const g of ctx.grants) if (matchGrant(g, req.action, r)) return { decision: "allow", reason: "\u0440\u0430\u0437\u0440\u0435\u0448\u0435\u043D\u043E \u0440\u0430\u043D\u0435\u0435" };
  }
  if (req.action === "read" || req.action === "question") {
    const risky = /(^|\/)\.env(\.|$)|id_rsa|\.pem$|\.keystore$|credentials|\.ssh\//i.test(joined);
    return risky ? { decision: "ask", reason: "\u0447\u0443\u0432\u0441\u0442\u0432\u0438\u0442\u0435\u043B\u044C\u043D\u044B\u0439 \u0444\u0430\u0439\u043B" } : { decision: "allow", reason: "\u0447\u0442\u0435\u043D\u0438\u0435" };
  }
  if (ctx.mode === "auto") return { decision: "allow", reason: "\u0440\u0435\u0436\u0438\u043C auto" };
  if (ctx.mode === "safe" && req.action === "shell" && resources.every(isSafeShell)) {
    return { decision: "allow", reason: "\u0431\u0435\u0437\u043E\u043F\u0430\u0441\u043D\u0430\u044F \u043A\u043E\u043C\u0430\u043D\u0434\u0430" };
  }
  return { decision: "ask", reason: "\u0442\u0440\u0435\u0431\u0443\u0435\u0442\u0441\u044F \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u0435" };
}
var grantKey = (action, pattern) => `${action}:${pattern}`;
function matchGrant(grant, action, resource) {
  const i = grant.indexOf(":");
  if (grant.slice(0, i) !== action) return false;
  const pat = grant.slice(i + 1);
  const re = new RegExp("^" + pat.split("*").map((s) => s.replace(/[.+?^${}()|[\]\\]/g, "\\$&")).join(".*") + "$");
  if (action === "shell" && SHELL_META.test(resource)) return false;
  return re.test(resource);
}

// ../../home/claude/rtools-agent/src/diff.mjs
var GREEN = [74, 222, 128];
var RED = [248, 113, 113];
var CYAN = [56, 189, 248];
var BG_ADD = [18, 52, 32];
var BG_DEL = [64, 26, 32];
function parsePatch(patch) {
  const rows = [];
  let o = 0;
  let n = 0;
  for (const line of String(patch ?? "").replace(/\r/g, "").split("\n")) {
    if (/^(Index: |={5,}|--- |\+\+\+ |diff --git |index [0-9a-f]+\.\.)/.test(line)) continue;
    const h = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$/.exec(line);
    if (h) {
      o = Number(h[1]);
      n = Number(h[2]);
      rows.push({ kind: "hunk", text: line.trim() });
      continue;
    }
    if (line.startsWith("\\")) continue;
    if (line.startsWith("+")) rows.push({ kind: "add", new: n++, text: line.slice(1) });
    else if (line.startsWith("-")) rows.push({ kind: "del", old: o++, text: line.slice(1) });
    else if (line.startsWith(" ")) rows.push({ kind: "ctx", old: o++, new: n++, text: line.slice(1) });
  }
  return rows;
}
var countChanges = (rows) => ({
  add: rows.filter((r) => r.kind === "add").length,
  del: rows.filter((r) => r.kind === "del").length
});
var STATUS = { added: "\u043D\u043E\u0432\u044B\u0439", deleted: "\u0443\u0434\u0430\u043B\u0451\u043D", modified: "\u0438\u0437\u043C\u0435\u043D\u0451\u043D", renamed: "\u043F\u0435\u0440\u0435\u0438\u043C\u0435\u043D\u043E\u0432\u0430\u043D" };
function fileHeader(f, rows) {
  const c = rows ? countChanges(rows) : { add: f.additions ?? 0, del: f.deletions ?? 0 };
  const add = f.additions ?? c.add;
  const del = f.deletions ?? c.del;
  return `${bold(f.file)}  ${dim(STATUS[f.status] ?? f.status ?? "")}  ${color(GREEN, "+" + add)} ${color(RED, "\u2212" + del)}`;
}
function tint(rgb, text, bgRgb) {
  if (COLOR_MODE === "none") return text;
  return bg(bgRgb) + fg(rgb) + text + RESET;
}
function renderDiff(patch, width, max = 12) {
  const rows = parsePatch(patch);
  const maxNo = rows.reduce((m, r) => Math.max(m, r.new ?? 0, r.old ?? 0), 0);
  const gw = Math.max(2, String(maxNo).length);
  const bodyW = Math.max(8, width - gw - 5);
  const all = rows.map((r) => {
    if (r.kind === "hunk") return "  " + color(CYAN, clip(r.text, width - 2));
    const no = String(r.kind === "del" ? r.old : r.new).padStart(gw);
    const mark = r.kind === "add" ? "+" : r.kind === "del" ? "\u2212" : " ";
    const text = clip(r.text.replace(/\t/g, "  "), bodyW);
    const pad = " ".repeat(Math.max(0, bodyW - vlen(text)));
    const gutter = dim(` ${no} `);
    if (r.kind === "add") return gutter + tint(GREEN, `${mark} ${text}${pad}`, BG_ADD);
    if (r.kind === "del") return gutter + tint(RED, `${mark} ${text}${pad}`, BG_DEL);
    return gutter + dim(`${mark} ${text}`);
  });
  if (all.length <= max) return { lines: all, hidden: 0 };
  const firstChange = Math.max(0, rows.findIndex((r) => r.kind === "add" || r.kind === "del") - 1);
  const start = Math.min(firstChange, all.length - max);
  return { lines: all.slice(start, start + max), hidden: all.length - max };
}

// ../../home/claude/rtools-agent/src/render.mjs
var T = {
  brand: [
    [167, 139, 250],
    [129, 140, 248],
    [56, 189, 248],
    [45, 212, 191]
  ],
  text: [226, 232, 240],
  muted: [148, 163, 184],
  faint: [100, 116, 139],
  accent: [129, 140, 248],
  ok: [74, 222, 128],
  warn: [250, 204, 21],
  err: [248, 113, 113],
  code: [253, 186, 116]
};
var C = (name, s) => color(T[name], s);
function fmtDur(ms) {
  if (ms < 1e3) return `${Math.max(0, Math.round(ms))}\u043C\u0441`;
  const s = ms / 1e3;
  if (s < 60) return `${s.toFixed(1)}\u0441`;
  const m = Math.floor(s / 60);
  return `${m}\u043C ${Math.round(s - m * 60)}\u0441`;
}
function fmtTok(n) {
  if (n < 1e3) return String(n);
  if (n < 1e6) return (n / 1e3).toFixed(n < 1e4 ? 1 : 0) + "k";
  return (n / 1e6).toFixed(1) + "M";
}
var B1 = "";
var B0 = "";
var K1 = "";
var K0 = "";
var I1 = "";
var I0 = "";
function inlineMarks(s) {
  return s.replace(/`([^`\n]+)`/g, `${K1}$1${K0}`).replace(/\*\*([^*\n]+)\*\*/g, `${B1}$1${B0}`).replace(/(^|[\s(])\*([^*\s][^*\n]*?)\*(?=[\s).,;:!?]|$)/g, `$1${I1}$2${I0}`);
}
function applyMarks(line, st2) {
  let out = "";
  const open = () => (st2.b ? CSI("1m") : "") + (st2.i ? CSI("3m") : "") + (st2.k ? fg(T.code) : "");
  out += open();
  for (const ch of line) {
    if (ch === B1) st2.b = true, out += CSI("1m");
    else if (ch === B0) st2.b = false, out += CSI("22m");
    else if (ch === I1) st2.i = true, out += CSI("3m");
    else if (ch === I0) st2.i = false, out += CSI("23m");
    else if (ch === K1) st2.k = true, out += fg(T.code);
    else if (ch === K0) st2.k = false, out += CSI("39m");
    else out += ch;
  }
  return COLOR_MODE === "none" ? strip(out).replace(/[\u0001-\u0006]/g, "") : out + (st2.b || st2.i || st2.k ? RESET : "");
}
function renderMarkdown(text, width) {
  const out = [];
  const lines = text.replace(/\r/g, "").split("\n");
  let inCode = false;
  for (let n = 0; n < lines.length; n++) {
    const raw = lines[n];
    const fence = /^\s*```(\w*)/.exec(raw);
    if (fence) {
      inCode = !inCode;
      if (inCode) out.push(dim("  \u250C\u2500 " + (fence[1] || "\u043A\u043E\u0434")));
      else out.push(dim("  \u2514\u2500"));
      continue;
    }
    if (inCode) {
      out.push(dim("  \u2502 ") + C("code", clip(raw.replace(/\t/g, "  "), width - 4)));
      continue;
    }
    const h = /^(#{1,3})\s+(.*)$/.exec(raw);
    if (h) {
      out.push("");
      out.push(bold(gradient(h[2], T.brand)));
      continue;
    }
    const li = /^(\s*)([-*•]|\d+[.)])\s+(.*)$/.exec(raw);
    const st2 = { b: false, i: false, k: false };
    if (li) {
      const indent = li[1].length;
      const bullet = /\d/.test(li[2]) ? li[2] : "\u2022";
      const lead = " ".repeat(indent) + C("accent", bullet) + " ";
      const pad = " ".repeat(indent + vlen(bullet) + 1);
      const wrapped2 = wrap(inlineMarks(li[3]), width - pad.length);
      wrapped2.forEach((l, i) => out.push((i ? pad : lead) + applyMarks(l, st2)));
      continue;
    }
    const wrapped = wrap(inlineMarks(raw), width);
    wrapped.forEach((l) => out.push(applyMarks(l, st2)));
  }
  while (out.length && strip(out.at(-1)).trim() === "") out.pop();
  return out;
}
var SUMMARY_KEYS = ["command", "filePath", "path", "pattern", "url", "query", "description", "name", "prompt"];
function toolSummary(input) {
  if (!input || typeof input !== "object") return "";
  for (const k of SUMMARY_KEYS) if (typeof input[k] === "string" && input[k]) return input[k].replace(/\s+/g, " ");
  const first = Object.values(input).find((v) => typeof v === "string");
  return typeof first === "string" ? first.replace(/\s+/g, " ") : "";
}
var ICON = { ok: ["\u2713", "ok"], error: ["\u2717", "err"], denied: ["\u2298", "warn"] };
function renderToolFinal(tool, width) {
  const [icon, col] = ICON[tool.status] ?? ["\u2022", "muted"];
  const dur = tool.t1 && tool.t0 ? fmtDur(tool.t1 - tool.t0) : "";
  const head = `${C(col, icon)} ${bold(tool.name)} ${C("faint", "\xB7")} ${C("muted", toolSummary(tool.input))}`;
  const lines = [padRight(head, dur ? dim(dur) : "", width)];
  const files = tool.status === "ok" ? tool.meta?.files : null;
  if (Array.isArray(files) && files.some((f) => f.patch)) {
    let budget = 14;
    for (const f of files) {
      lines.push("  " + fileHeader(f, parsePatch(f.patch)));
      const d = renderDiff(f.patch, width - 2, Math.max(4, budget));
      budget -= d.lines.length;
      lines.push(...d.lines.map((l) => " " + l));
      if (d.hidden) lines.push(dim(`    \u2026 \u0435\u0449\u0451 ${d.hidden} \u0441\u0442\u0440. \u0438\u0437\u043C\u0435\u043D\u0435\u043D\u0438\u0439`));
    }
    return lines;
  }
  const body = tool.status === "ok" ? tool.output ?? "" : tool.error ?? "";
  const bodyLines = strip(body).replace(/\r/g, "").split("\n").filter((l, i, a) => !(i === a.length - 1 && l === ""));
  const max = 4;
  bodyLines.slice(0, max).forEach((l) => lines.push(dim("  \u2502 ") + (tool.status === "ok" ? dim(clip(l, width - 4)) : C(col, clip(l, width - 4)))));
  if (bodyLines.length > max) lines.push(dim(`  \u2502 \u2026 \u0435\u0449\u0451 ${bodyLines.length - max} \u0441\u0442\u0440.`));
  return lines;
}
function padRight(left, right, width) {
  const gap = width - vlen(left) - vlen(right);
  if (gap < 1) return clip(left, width - vlen(right) - 1) + " " + right;
  return left + " ".repeat(gap) + right;
}
function renderBlock(b, width) {
  switch (b.kind) {
    case "user": {
      const w = wrap(b.text, width - 2);
      return ["", ...w.map((l, i) => (i ? "  " : C("accent", "\u276F ")) + bold(l))];
    }
    case "assistant":
      return ["", ...renderMarkdown(b.text, width)];
    case "reasoning": {
      const first = b.text.split("\n").find((l) => l.trim()) ?? "";
      return [dim(italic("\u273B " + clip(first.trim(), width - 4) + `  (${b.text.length} \u0441\u0438\u043C\u0432.)`))];
    }
    case "tool":
      return renderToolFinal(b.tool, width);
    case "notice":
      return [C("warn", "\u25AA ") + dim(b.text)];
    case "error":
      return ["", ...wrap(b.text, width - 2).map((l, i) => (i ? "  " : C("err", "\u2717 ")) + C("err", l))];
    case "raw":
      return b.lines;
    default:
      return [];
  }
}
var LOGO = [
  "\u2588\u2580\u2588 \u2580\u2588\u2580 \u2588\u2580\u2588 \u2588\u2580\u2588 \u2588   \u2588\u2580\u2580",
  "\u2588\u2580\u2584  \u2588  \u2588 \u2588 \u2588 \u2588 \u2588   \u2580\u2580\u2588",
  "\u2580 \u2580  \u2580  \u2580\u2580\u2580 \u2580\u2580\u2580 \u2580\u2580\u2580 \u2580\u2580\u2580"
];
function renderLogo(t, reveal = 1, width = 80) {
  const lines = LOGO.map((row, r) => {
    const visible = [...row].slice(0, Math.ceil([...row].length * reveal)).join("");
    return "  " + gradient(visible, T.brand, (t / 2400 + r * 0.04) % 1);
  });
  const sub = "  " + dim("\u0430\u0433\u0435\u043D\u0442\u043D\u0430\u044F \u0441\u0440\u0435\u0434\u0430 \xB7 Ubuntu \xB7 PRoot");
  return [...lines, reveal >= 1 ? sub : ""].map((l) => clip(l, width - 1));
}
function box(title, bodyLines, width, edgeRgb, sideRgb = edgeRgb) {
  const inner = width - 2;
  const e = (s) => fg(edgeRgb) + s + CSI("39m");
  const sd = (s) => fg(sideRgb) + s + CSI("39m");
  const t = title ? ` ${title} ` : "";
  const top = e("\u256D") + e("\u2500") + t + e("\u2500".repeat(Math.max(0, inner - 1 - vlen(t)))) + e("\u256E");
  const mid = bodyLines.map((l) => sd("\u2502") + " " + padEnd(clip(l, inner - 2), inner - 2) + " " + sd("\u2502"));
  const bot = e("\u2570" + "\u2500".repeat(inner) + "\u256F");
  return [top, ...mid, bot];
}
function liveTool(t, st2, now, width) {
  const el = fmtDur(now - t.t0);
  const waiting = st2.perms.some((p) => p.toolId === t.id);
  const sp = waiting ? C("warn", "\u25C6") : C("accent", spin(now - t.t0, "braille"));
  const label = waiting ? C("warn", "\u0436\u0434\u0451\u0442 \u0440\u0430\u0437\u0440\u0435\u0448\u0435\u043D\u0438\u044F") : dim(el);
  const head = `${sp} ${bold(t.name || "tool")} ${C("faint", "\xB7")} ${C("muted", toolSummary(t.input) || "\u043F\u043E\u0434\u0433\u043E\u0442\u043E\u0432\u043A\u0430\u2026")}`;
  return [padRight(head, label, width)];
}
function renderInput(input, st2, now, width) {
  const inner = width - 4;
  const busy = st2.running;
  const k = busy ? Math.round(pulse(now, 1400) * 6) / 6 : 0;
  const border = busy ? mix(T.faint, T.accent, k) : T.faint;
  const placeholder = dim("\u0421\u043F\u0440\u043E\u0441\u0438\u0442\u0435 \u0447\u0442\u043E-\u043D\u0438\u0431\u0443\u0434\u044C\u2026 (/help)");
  const prompt = C("accent", "\u276F ");
  const text = input.text;
  let rows;
  if (!text) rows = [prompt + placeholder];
  else rows = wrap(text, inner - 2).map((l, i) => (i ? "  " : prompt) + l);
  const lines = box("", rows, width, border, T.faint);
  const before = wrap(text.slice(0, input.cursor), inner - 2);
  const row = Math.max(0, before.length - 1);
  const col = 2 + 2 + vlen(before.at(-1) ?? "");
  return { lines, cursor: { row: 1 + row, col } };
}
function renderPermission(p, st2, now, width) {
  const k = Math.round(pulse(now, 1100) * 6) / 6;
  const border = mix(T.warn, [255, 255, 255], k * 0.25);
  const inner = width - 4;
  const body = [];
  const files = (p.metadata?.files ?? []).filter((f) => f.patch);
  const isWrite = isWriteAction(p.action);
  const verb = isWrite ? "\u041F\u0440\u0438\u043C\u0435\u043D\u0438\u0442\u044C \u043F\u0440\u0430\u0432\u043A\u0443" : "\u0420\u0430\u0437\u0440\u0435\u0448\u0438\u0442\u044C";
  body.push(`${C("warn", "\u25C6")} ${bold(verb)}${isWrite ? "" : " " + C("muted", p.action)}?`);
  let hidden = 0;
  if (files.length) {
    const rows = st2.termRows || 24;
    const cap = p.expanded ? Math.max(6, rows - 12) : 8;
    for (const f of files) {
      body.push("  " + fileHeader(f, parsePatch(f.patch)));
      const d = renderDiff(f.patch, inner - 2, cap);
      hidden += d.hidden;
      body.push(...d.lines.map((l) => " " + l));
    }
    if (hidden || p.expanded) {
      const more = hidden ? `\u2026 \u0435\u0449\u0451 ${hidden} \u0441\u0442\u0440. \u2014 ` : "";
      body.push(dim(`  ${more}`) + bold("d") + " " + dim(p.expanded ? "\u0441\u0432\u0435\u0440\u043D\u0443\u0442\u044C" : "\u0440\u0430\u0437\u0432\u0435\u0440\u043D\u0443\u0442\u044C"));
    }
  } else {
    wrap(p.resources.join("\n"), inner - 2).slice(0, 6).forEach((l) => body.push("  " + C("code", l)));
  }
  const keys = [`${bold("y")} ${dim("\u043E\u0434\u0438\u043D \u0440\u0430\u0437")}`];
  const pat = grantPattern(p);
  if (pat) keys.push(`${bold("a")} ${dim(isWrite ? "\u0432\u0441\u0435\u0433\u0434\u0430 \u0434\u043B\u044F \u0444\u0430\u0439\u043B\u0430" : "\u0432\u0441\u0435\u0433\u0434\u0430 " + clip(pat, 18))}`);
  keys.push(`${bold("n")} ${dim("\u043E\u0442\u043A\u043B\u043E\u043D\u0438\u0442\u044C")}`);
  body.push(keys.join("   "));
  const lines = box(C("warn", isWrite ? "\u043F\u0440\u0430\u0432\u043A\u0430 \u0444\u0430\u0439\u043B\u0430" : "\u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u0435"), body, width, border, T.warn);
  return { lines, cursor: null };
}
function renderStatus(st2, width) {
  const modelFull = st2.model ? `${st2.model.providerID}/${st2.model.id}` : "\u043D\u0435\u0442 \u043C\u043E\u0434\u0435\u043B\u0438";
  const modelShort = st2.model ? st2.model.id : "\u043D\u0435\u0442 \u043C\u043E\u0434\u0435\u043B\u0438";
  const tokens = dim(`\u2191${fmtTok(st2.usage.input)} \u2193${fmtTok(st2.usage.output)}`);
  const modeC = st2.mode === "auto" ? C("warn", st2.mode) : C("ok", st2.mode);
  const cost = st2.usage.cost > 0 ? dim("$" + st2.usage.cost.toFixed(3)) : null;
  const sep = dim(" \xB7 ");
  const right = dim(st2.running ? "esc \u2014 \u043F\u0440\u0435\u0440\u0432\u0430\u0442\u044C" : "/help");
  const variants = [
    [C("accent", "build"), dim(modelFull), modeC, tokens, cost],
    [C("accent", "build"), dim(modelShort), modeC, tokens],
    [dim(modelShort), modeC, tokens],
    [modeC, tokens],
    [modeC]
  ];
  for (const v of variants) {
    const left = v.filter(Boolean).join(sep);
    if (vlen(left) + vlen(right) + 3 <= width) return " " + padRight(left, right, width - 2);
  }
  return " " + clip(modeC, width - 2);
}
function renderLive(st2, input, now, termWidth) {
  st2.termRows = process.stdout.rows || 24;
  const width = Math.max(20, termWidth - 1);
  const lines = [];
  for (const it of st2.items) {
    if (it.type === "text") {
      it.reveal.tick(now);
      const vis = it.reveal.visible.replace(/[\ud800-\udbff]$/, "");
      if (vis.trim()) {
        lines.push("");
        const md = renderMarkdown(vis, width);
        lines.push(...md);
        if (!it.ended || !it.reveal.done) lines[lines.length - 1] += C("accent", "\u258D");
      }
    } else if (it.type === "reasoning") {
      it.reveal.tick(now);
      const last = it.reveal.visible.split("\n").filter((l) => l.trim()).at(-1) ?? "";
      lines.push(dim(italic("\u273B " + clip(last.trim(), width - 4))));
    } else if (it.type === "tool") {
      lines.push(...liveTool(it, st2, now, width));
    }
  }
  if (st2.running) {
    const active = st2.items.some((i) => i.type === "tool" && (i.status === "running" || i.status === "input") || i.type === "text" && !i.ended);
    if (!active && st2.perms.length === 0) {
      const label = shimmer("\u0414\u0443\u043C\u0430\u044E\u2026", now, T.faint, [255, 255, 255]);
      lines.push(`${C("accent", spin(now, "dots"))} ${label}  ${dim(fmtDur(now - st2.startedAt))}`);
    }
  }
  lines.push("");
  let cursor2 = null;
  let body;
  if (st2.perms.length) body = renderPermission(st2.perms[0], st2, now, width);
  else body = renderInput(input, st2, now, width);
  const top = lines.length;
  lines.push(...body.lines);
  if (body.cursor) cursor2 = { row: top + body.cursor.row, col: body.cursor.col };
  lines.push(renderStatus(st2, width));
  return { lines: lines.map((l) => clip(l, width)), cursor: cursor2 };
}

// ../../home/claude/rtools-agent/src/term.mjs
var SYNC_ON = "\x1B[?2026h";
var SYNC_OFF = "\x1B[?2026l";
var EL0 = "\x1B[K";
var LiveRegion = class {
  constructor(out = process.stdout) {
    this.out = out;
    this.height = 0;
    this.cursorRow = 0;
    this.prev = [];
    this.prevWidth = 0;
    this.sync = true;
    this.stats = { frames: 0, full: 0, bytes: 0 };
  }
  get width() {
    return this.out.columns || 80;
  }
  /** Перейти на строку r области (только по уже существующим строкам). */
  _moveTo(r, st2) {
    if (r > st2.row) st2.s += `\x1B[${r - st2.row}B`;
    else if (r < st2.row) st2.s += cursor.up(st2.row - r);
    st2.row = r;
    st2.s += "\r";
  }
  draw(lines, cursorPos = null, printAbove = []) {
    const width = this.width;
    const full = printAbove.length > 0 || this.height === 0 || width !== this.prevWidth;
    const head = (this.sync ? SYNC_ON : "") + cursor.hide;
    const st2 = { s: head, row: this.cursorRow };
    if (full) {
      st2.s += this._rewind();
      for (const l of printAbove) st2.s += l + RESET + EL0 + "\n";
      st2.s += lines.join(RESET + "\n") + RESET;
      st2.row = Math.max(0, lines.length - 1);
      this.stats.full++;
    } else {
      const prev = this.prev;
      for (let i = 0; i < lines.length; i++) {
        if (i < prev.length) {
          if (prev[i] !== lines[i]) {
            this._moveTo(i, st2);
            st2.s += lines[i] + RESET + EL0;
          }
        } else if (i === 0) {
          this._moveTo(0, st2);
          st2.s += lines[0] + RESET + EL0;
        } else {
          this._moveTo(i - 1, st2);
          st2.s += "\r\n" + lines[i] + RESET + EL0;
          st2.row = i;
        }
      }
      if (lines.length < prev.length) {
        this._moveTo(lines.length, st2);
        st2.s += "\x1B[J";
      }
    }
    this.height = lines.length;
    this.prev = lines.slice();
    this.prevWidth = width;
    const last = Math.max(0, lines.length - 1);
    const target = Math.min(cursorPos ? cursorPos.row : last, last);
    if (target !== st2.row || cursorPos) {
      this._moveTo(target, st2);
      if (cursorPos && cursorPos.col > 0) st2.s += `\x1B[${cursorPos.col}C`;
    }
    this.cursorRow = st2.row;
    if (cursorPos) st2.s += cursor.show;
    if (this.sync) st2.s += SYNC_OFF;
    this.stats.frames++;
    if (st2.s.length > head.length + (this.sync ? SYNC_OFF.length : 0)) {
      this.stats.bytes += st2.s.length;
      this.out.write(st2.s);
    }
  }
  /** Вернуть курсор в начало области и очистить всё ниже. */
  _rewind() {
    if (this.height > 0) return cursor.up(this.cursorRow) + "\r" + cursor.clearDown;
    return "";
  }
  /** Убрать область с экрана (перед выходом или смешанным выводом). */
  clear() {
    this.out.write(this._rewind() + cursor.show);
    this.reset();
  }
  /** Оставить последнюю отрисовку на экране и перейти на новую строку. */
  release() {
    if (this.height > 0) this.out.write("\n".repeat(Math.max(0, this.height - 1 - this.cursorRow)) + "\n" + cursor.show);
    this.reset();
  }
  /** Забыть область (например, после очистки экрана извне). */
  reset() {
    this.height = 0;
    this.cursorRow = 0;
    this.prev = [];
  }
};

// ../../home/claude/rtools-agent/src/input.mjs
var PASTE_ON = "\x1B[?2004h";
var PASTE_OFF = "\x1B[?2004l";
var enableKeys = (out) => out.write(PASTE_ON);
var disableKeys = (out) => out.write(PASTE_OFF);
var SEQ = /* @__PURE__ */ new Map([
  ["\x1B[A", "up"],
  ["\x1BOA", "up"],
  ["\x1B[B", "down"],
  ["\x1BOB", "down"],
  ["\x1B[C", "right"],
  ["\x1BOC", "right"],
  ["\x1B[D", "left"],
  ["\x1BOD", "left"],
  ["\x1B[H", "home"],
  ["\x1BOH", "home"],
  ["\x1B[1~", "home"],
  ["\x1B[F", "end"],
  ["\x1BOF", "end"],
  ["\x1B[4~", "end"],
  ["\x1B[3~", "delete"],
  ["\x1B[5~", "pageup"],
  ["\x1B[6~", "pagedown"],
  ["\x1B[1;5C", "wordright"],
  ["\x1B[1;5D", "wordleft"],
  ["\x1B[1;3C", "wordright"],
  ["\x1B[1;3D", "wordleft"],
  ["\x1Bb", "wordleft"],
  ["\x1Bf", "wordright"],
  ["\x1B\r", "newline"],
  ["\x1B\n", "newline"],
  ["\x1B[13;2u", "newline"],
  ["\x1B[13;3u", "newline"]
]);
function createKeyParser() {
  let pasting = false;
  let pasteBuf = "";
  return function parse(chunk) {
    const events = [];
    let s = chunk;
    while (s.length) {
      if (pasting) {
        const end = s.indexOf("\x1B[201~");
        if (end === -1) {
          pasteBuf += s;
          return events;
        }
        pasteBuf += s.slice(0, end);
        events.push({ paste: pasteBuf });
        pasteBuf = "";
        pasting = false;
        s = s.slice(end + 6);
        continue;
      }
      if (s.startsWith("\x1B[200~")) {
        pasting = true;
        s = s.slice(6);
        continue;
      }
      if (s === "\x1B") {
        events.push({ name: "escape" });
        break;
      }
      let hit = null;
      if (s[0] === "\x1B") {
        for (const [seq, name] of SEQ) if (s.startsWith(seq) && (!hit || seq.length > hit[0].length)) hit = [seq, name];
      }
      if (hit) {
        events.push({ name: hit[1] });
        s = s.slice(hit[0].length);
        continue;
      }
      if (s[0] === "\x1B") {
        const m = /^\x1b(\[[0-9;?]*[ -\/]*[@-~]|O.|.)/.exec(s);
        s = s.slice(m ? m[0].length : 1);
        continue;
      }
      const ch = String.fromCodePoint(s.codePointAt(0));
      s = s.slice(ch.length);
      switch (ch) {
        case "\r":
        case "\n":
          events.push({ name: "enter" });
          break;
        case "\x7F":
        case "\b":
          events.push({ name: "backspace" });
          break;
        case "":
          events.push({ name: "ctrl-c" });
          break;
        case "":
          events.push({ name: "ctrl-d" });
          break;
        case "":
          events.push({ name: "home" });
          break;
        case "":
          events.push({ name: "end" });
          break;
        case "\v":
          events.push({ name: "kill-eol" });
          break;
        case "":
          events.push({ name: "kill-bol" });
          break;
        case "":
          events.push({ name: "kill-word" });
          break;
        case "\f":
          events.push({ name: "ctrl-l" });
          break;
        case "	":
          events.push({ name: "tab" });
          break;
        default:
          if (ch >= " ") events.push({ text: ch });
      }
    }
    return events;
  };
}
var Editor = class {
  constructor() {
    this.text = "";
    this.cursor = 0;
    this.history = [];
    this.hIdx = -1;
    this.draft = "";
  }
  set(t) {
    this.text = t;
    this.cursor = t.length;
  }
  insert(s) {
    this.text = this.text.slice(0, this.cursor) + s + this.text.slice(this.cursor);
    this.cursor += s.length;
  }
  _wordLeft() {
    let i = this.cursor;
    while (i > 0 && /\s/.test(this.text[i - 1])) i--;
    while (i > 0 && !/\s/.test(this.text[i - 1])) i--;
    return i;
  }
  _wordRight() {
    let i = this.cursor;
    while (i < this.text.length && /\s/.test(this.text[i])) i++;
    while (i < this.text.length && !/\s/.test(this.text[i])) i++;
    return i;
  }
  /** Возвращает "submit" | "changed" | null. */
  key(ev) {
    if (ev.text) return this.insert(ev.text), "changed";
    if (ev.paste != null) return this.insert(ev.paste.replace(/\r\n?/g, "\n")), "changed";
    const t = this.text;
    switch (ev.name) {
      case "enter": {
        if (t.endsWith("\\") && this.cursor === t.length) {
          this.text = t.slice(0, -1) + "\n";
          this.cursor = this.text.length;
          return "changed";
        }
        return "submit";
      }
      case "newline":
        return this.insert("\n"), "changed";
      case "backspace":
        if (this.cursor > 0) {
          const prev = [...t.slice(0, this.cursor)].pop();
          this.text = t.slice(0, this.cursor - prev.length) + t.slice(this.cursor);
          this.cursor -= prev.length;
        }
        return "changed";
      case "delete":
        if (this.cursor < t.length) {
          const next = String.fromCodePoint(t.codePointAt(this.cursor));
          this.text = t.slice(0, this.cursor) + t.slice(this.cursor + next.length);
        }
        return "changed";
      case "left":
        this.cursor = Math.max(0, this.cursor - ([...t.slice(0, this.cursor)].pop()?.length ?? 0));
        return "changed";
      case "right":
        this.cursor = Math.min(t.length, this.cursor + (t[this.cursor] ? String.fromCodePoint(t.codePointAt(this.cursor)).length : 0));
        return "changed";
      case "wordleft":
        this.cursor = this._wordLeft();
        return "changed";
      case "wordright":
        this.cursor = this._wordRight();
        return "changed";
      case "home":
        this.cursor = t.lastIndexOf("\n", this.cursor - 1) + 1;
        return "changed";
      case "end": {
        const e = t.indexOf("\n", this.cursor);
        this.cursor = e === -1 ? t.length : e;
        return "changed";
      }
      case "kill-eol": {
        const e = t.indexOf("\n", this.cursor);
        this.text = t.slice(0, this.cursor) + (e === -1 ? "" : t.slice(e));
        return "changed";
      }
      case "kill-bol": {
        const b = t.lastIndexOf("\n", this.cursor - 1) + 1;
        this.text = t.slice(0, b) + t.slice(this.cursor);
        this.cursor = b;
        return "changed";
      }
      case "kill-word": {
        const b = this._wordLeft();
        this.text = t.slice(0, b) + t.slice(this.cursor);
        this.cursor = b;
        return "changed";
      }
      case "up":
        if (!t.includes("\n") || this.cursor <= t.indexOf("\n")) {
          if (this.hIdx < this.history.length - 1) {
            if (this.hIdx === -1) this.draft = t;
            this.hIdx++;
            this.set(this.history[this.history.length - 1 - this.hIdx]);
          }
        } else this.cursor = Math.max(0, t.lastIndexOf("\n", t.lastIndexOf("\n", this.cursor - 1) - 1) + 1);
        return "changed";
      case "down":
        if (this.hIdx >= 0) {
          this.hIdx--;
          this.set(this.hIdx === -1 ? this.draft : this.history[this.history.length - 1 - this.hIdx]);
        }
        return "changed";
      default:
        return null;
    }
  }
  /** Забрать введённое и сохранить в истории. */
  take() {
    const v = this.text;
    if (v.trim() && this.history.at(-1) !== v) this.history.push(v);
    this.text = "";
    this.cursor = 0;
    this.hIdx = -1;
    this.draft = "";
    return v;
  }
};

// ../../home/claude/rtools-agent/src/main.mjs
var VERSION = "0.2.0";
var HELP = `rtools-agent ${VERSION} \u2014 \u0430\u0433\u0435\u043D\u0442\u043D\u0430\u044F \u0441\u0440\u0435\u0434\u0430 \u043D\u0430 \u0434\u0432\u0438\u0436\u043A\u0435 OpenCode

\u0418\u0441\u043F\u043E\u043B\u044C\u0437\u043E\u0432\u0430\u043D\u0438\u0435:
  rtools-agent [\u043E\u043F\u0446\u0438\u0438]            \u0438\u043D\u0442\u0435\u0440\u0430\u043A\u0442\u0438\u0432\u043D\u044B\u0439 \u0440\u0435\u0436\u0438\u043C
  rtools-agent -p "\u0437\u0430\u043F\u0440\u043E\u0441"        \u043E\u0434\u0438\u043D \u0437\u0430\u043F\u0440\u043E\u0441, \u0432\u044B\u0432\u043E\u0434 \u0432 stdout (\u0431\u0435\u0437 TUI)
  echo "\u0437\u0430\u043F\u0440\u043E\u0441" | rtools-agent    \u0442\u043E \u0436\u0435 \u0447\u0435\u0440\u0435\u0437 stdin

\u041E\u043F\u0446\u0438\u0438:
  --mode ask|safe|auto   \u0440\u0435\u0436\u0438\u043C \u043F\u0440\u0430\u0432 (\u043F\u043E \u0443\u043C\u043E\u043B\u0447\u0430\u043D\u0438\u044E ask)
  --model \u043F\u0440\u043E\u0432\u0430\u0439\u0434\u0435\u0440/id   \u0432\u044B\u0431\u0440\u0430\u0442\u044C \u043C\u043E\u0434\u0435\u043B\u044C
  --config \u0444\u0430\u0439\u043B.json     \u043A\u043E\u043D\u0444\u0438\u0433 \u043F\u0440\u043E\u0432\u0430\u0439\u0434\u0435\u0440\u043E\u0432 (\u0438\u043D\u0430\u0447\u0435 \u0431\u0435\u0440\u0451\u0442\u0441\u044F \u043A\u043E\u043D\u0444\u0438\u0433 OpenCode)
  --cwd \u043A\u0430\u0442\u0430\u043B\u043E\u0433          \u0440\u0430\u0431\u043E\u0447\u0438\u0439 \u043A\u0430\u0442\u0430\u043B\u043E\u0433 \u043F\u0440\u043E\u0435\u043A\u0442\u0430
  --yes                  \u0432 -p \u0440\u0435\u0436\u0438\u043C\u0435: \u0440\u0430\u0437\u0440\u0435\u0448\u0438\u0442\u044C \u0432\u0441\u0451, \u043A\u0440\u043E\u043C\u0435 \u0437\u0430\u043F\u0440\u0435\u0449\u0451\u043D\u043D\u043E\u0433\u043E (= --mode auto)
  -h, --help  -v, --version
`;
function parseArgs(argv) {
  const o = { mode: "ask", prompt: null, cwd: process.cwd(), model: void 0, config: void 0, yes: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => argv[++i];
    if (a === "-h" || a === "--help") o.help = true;
    else if (a === "-v" || a === "--version") o.version = true;
    else if (a === "-p" || a === "--print") o.prompt = next();
    else if (a === "--mode") o.mode = next();
    else if (a === "--model") o.model = next();
    else if (a === "--config") o.config = next();
    else if (a === "--cwd") o.cwd = next();
    else if (a === "--yes") o.yes = true;
    else if (!a.startsWith("-") && o.prompt == null) o.prompt = a;
    else {
      console.error(`\u041D\u0435\u0438\u0437\u0432\u0435\u0441\u0442\u043D\u0430\u044F \u043E\u043F\u0446\u0438\u044F: ${a}`);
      process.exit(2);
    }
  }
  if (!(o.mode in MODES)) {
    console.error(`\u041D\u0435\u0438\u0437\u0432\u0435\u0441\u0442\u043D\u044B\u0439 \u0440\u0435\u0436\u0438\u043C: ${o.mode} (ask|safe|auto)`);
    process.exit(2);
  }
  if (o.yes) o.mode = "auto";
  return o;
}
var opts = parseArgs(process.argv.slice(2));
if (opts.help) process.stdout.write(HELP), process.exit(0);
if (opts.version) console.log(VERSION), process.exit(0);
var configJson = opts.config ? readFileSync(opts.config, "utf8") : process.env.RTOOLS_AGENT_CONFIG;
var interactive = process.stdin.isTTY && process.stdout.isTTY && opts.prompt == null;
var engine = await createEngine({ cwd: opts.cwd, configJson, model: opts.model });
var st = createState({ mode: opts.mode, cwd: opts.cwd });
var policyCtx = { mode: opts.mode, grants: /* @__PURE__ */ new Set(), workspace: opts.cwd };
var audit = [];
function onEvent(ev) {
  const now = performance.now();
  reduce(st, ev, now);
  if (ev.type !== "permission.asked") return;
  for (const p of [...st.perms]) {
    if (p.handled) continue;
    p.handled = true;
    const { decision, reason } = decide(p, policyCtx);
    audit.push({ t: Date.now(), action: p.action, resources: p.resources, decision, reason });
    if (decision === "ask") continue;
    st.perms = st.perms.filter((x) => x !== p);
    if (decision === "allow") engine.reply(p.id, "once").catch(() => {
    });
    else {
      engine.reply(p.id, "reject", `\u0417\u0430\u043F\u0440\u0435\u0449\u0435\u043D\u043E \u043F\u043E\u043B\u0438\u0442\u0438\u043A\u043E\u0439: ${reason}`).catch(() => {
      });
      st.out.push({ kind: "notice", text: `\u0437\u0430\u0431\u043B\u043E\u043A\u0438\u0440\u043E\u0432\u0430\u043D\u043E: ${p.resources[0]?.slice(0, 80)} (${reason})` });
    }
  }
}
engine.on(onEvent);
await engine.newSession();
st.model = engine.model;
if (!interactive) await runPrint();
else await runInteractive();
async function runPrint() {
  let text = opts.prompt;
  if (text == null) {
    text = "";
    for await (const c of process.stdin) text += c;
  }
  text = text.trim();
  if (!text) console.error("\u041F\u0443\u0441\u0442\u043E\u0439 \u0437\u0430\u043F\u0440\u043E\u0441"), await engine.close(), process.exit(2);
  let failed = false;
  let streamed = 0;
  const names = /* @__PURE__ */ new Map();
  engine.on((ev) => {
    const d = ev.data ?? {};
    if (ev.type === "session.tool.input.started") names.set(d.id, d.name);
    if (ev.type === "session.text.delta") process.stdout.write(d.delta ?? ""), streamed++;
    if (ev.type === "session.text.ended" && streamed) process.stdout.write("\n"), streamed = 0;
    if (ev.type === "session.tool.called") process.stderr.write(`
\u25B8 ${names.get(d.id) ?? d.name ?? "tool"} ${JSON.stringify(d.input ?? {}).slice(0, 120)}
`);
    if (ev.type === "permission.asked") {
      const p = st.perms.find((x) => x.id === d.id);
      if (p) {
        st.perms = st.perms.filter((x) => x !== p);
        process.stderr.write(`\u2717 \u043D\u0443\u0436\u043D\u043E \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u0435, \u043E\u0442\u043A\u0430\u0437\u0430\u043D\u043E: ${d.action} ${d.resources?.[0] ?? ""}
`);
        engine.reply(d.id, "reject", "\u041D\u0435\u0442 \u0438\u043D\u0442\u0435\u0440\u0430\u043A\u0442\u0438\u0432\u043D\u043E\u0433\u043E \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u044F").catch(() => {
        });
      }
    }
    if (ev.type === "session.execution.failed") failed = true, process.stderr.write(`\u2717 ${d.error?.message ?? "\u043E\u0448\u0438\u0431\u043A\u0430"}
`);
  });
  const done = new Promise((res) => engine.on((ev) => /^session\.execution\.(succeeded|failed|interrupted)$/.test(ev.type) && res(ev.type)));
  await engine.send(text);
  const end = await done;
  await engine.close();
  process.exit(failed || end !== "session.execution.succeeded" ? 1 : 0);
}
async function runInteractive() {
  const out = process.stdout;
  const region = new LiveRegion(out);
  const editor = new Editor();
  const parse = createKeyParser();
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  let dirty = true;
  let exiting = false;
  let lastCtrlC = 0;
  const cleanup = async () => {
    if (exiting) return;
    exiting = true;
    clearInterval(timer);
    region.clear();
    disableKeys(out);
    out.write(cursor.show);
    try {
      process.stdin.setRawMode(false);
    } catch {
    }
    process.stdin.pause();
    await engine.close().catch(() => {
    });
    process.exit(0);
  };
  process.stdin.setRawMode(true);
  process.stdin.setEncoding("utf8");
  process.stdin.resume();
  enableKeys(out);
  if (!process.env.RTOOLS_NO_ANIM) {
    const t0 = performance.now();
    for (let i = 0; i <= 16; i++) {
      const t = performance.now() - t0;
      region.draw(renderLogo(t, Math.min(1, i / 12), region.width), null);
      await sleep(36);
    }
  }
  region.draw([], null, renderLogo(1200, 1, region.width));
  region.reset();
  const block = (b) => renderBlock(b, Math.max(20, region.width - 1));
  const say = (text, kind = "notice") => st.out.push({ kind, text });
  function frame() {
    const now = performance.now();
    for (const it of st.items) if (it.type === "text" || it.type === "reasoning") it.reveal.tick(now);
    commit(st);
    const animated = st.running || st.perms.length > 0 || st.items.length > 0;
    if (!animated && !dirty) return;
    dirty = false;
    const above = [];
    while (st.out.length) above.push(...block(st.out.shift()));
    const { lines, cursor: pos } = renderLive(st, editor, now, region.width);
    const max = Math.max(4, (out.rows || 24) - 1);
    let L = lines;
    let c = pos;
    if (L.length > max) {
      const cut = L.length - max;
      L = L.slice(cut);
      c = pos ? { ...pos, row: pos.row - cut } : null;
      if (c && c.row < 0) c = null;
    }
    region.draw(L, c, above);
  }
  const timer = setInterval(frame, 33);
  function onSubmit() {
    const text = editor.take().trim();
    if (!text) return;
    if (text.startsWith("/")) return slash(text);
    if (st.running) return say("\u0410\u0433\u0435\u043D\u0442 \u0437\u0430\u043D\u044F\u0442. \u041D\u0430\u0436\u043C\u0438\u0442\u0435 Esc, \u0447\u0442\u043E\u0431\u044B \u043F\u0440\u0435\u0440\u0432\u0430\u0442\u044C.");
    if (!engine.model) return say("\u041C\u043E\u0434\u0435\u043B\u044C \u043D\u0435 \u043D\u0430\u0441\u0442\u0440\u043E\u0435\u043D\u0430. \u0417\u0430\u0434\u0430\u0439\u0442\u0435 \u043F\u0440\u043E\u0432\u0430\u0439\u0434\u0435\u0440\u0430 \u0432 \u043A\u043E\u043D\u0444\u0438\u0433\u0435 OpenCode \u0438\u043B\u0438 --config.", "error");
    st.out.push({ kind: "user", text });
    engine.send(text).catch((e) => st.out.push({ kind: "error", text: String(e?.message ?? e) }));
  }
  async function slash(line) {
    const [cmd, ...args] = line.slice(1).split(/\s+/);
    switch (cmd) {
      case "help":
        st.out.push({
          kind: "raw",
          lines: [
            "",
            bold("\u041A\u043E\u043C\u0430\u043D\u0434\u044B"),
            `  ${bold("/mode")} ask|safe|auto   \u0440\u0435\u0436\u0438\u043C \u043F\u0440\u0430\u0432 (\u0441\u0435\u0439\u0447\u0430\u0441: ${st.mode})`,
            `  ${bold("/grants")}               \u0437\u0430\u043F\u043E\u043C\u043D\u0435\u043D\u043D\u044B\u0435 \u0440\u0430\u0437\u0440\u0435\u0448\u0435\u043D\u0438\u044F`,
            `  ${bold("/audit")}                \u043F\u043E\u0441\u043B\u0435\u0434\u043D\u0438\u0435 \u0440\u0435\u0448\u0435\u043D\u0438\u044F \u043F\u043E\u043B\u0438\u0442\u0438\u043A\u0438`,
            `  ${bold("/compact")}              \u0441\u0436\u0430\u0442\u044C \u043A\u043E\u043D\u0442\u0435\u043A\u0441\u0442 \u0441\u0435\u0441\u0441\u0438\u0438`,
            `  ${bold("/new")}                  \u043D\u043E\u0432\u0430\u044F \u0441\u0435\u0441\u0441\u0438\u044F`,
            `  ${bold("/clear")}                \u043E\u0447\u0438\u0441\u0442\u0438\u0442\u044C \u044D\u043A\u0440\u0430\u043D`,
            `  ${bold("/exit")}                 \u0432\u044B\u0445\u043E\u0434`,
            dim("  Esc \u2014 \u043F\u0440\u0435\u0440\u0432\u0430\u0442\u044C \xB7 Alt+Enter \u0438\u043B\u0438 \xAB\\\xBB + Enter \u2014 \u043D\u043E\u0432\u0430\u044F \u0441\u0442\u0440\u043E\u043A\u0430 \xB7 \u2191 \u0438\u0441\u0442\u043E\u0440\u0438\u044F")
          ]
        });
        break;
      case "mode": {
        const m = args[0];
        if (!m) say(`\u0420\u0435\u0436\u0438\u043C: ${st.mode} \u2014 ${MODES[st.mode]}`);
        else if (!(m in MODES)) say(`\u041D\u0435\u0442 \u0442\u0430\u043A\u043E\u0433\u043E \u0440\u0435\u0436\u0438\u043C\u0430. \u0414\u043E\u0441\u0442\u0443\u043F\u043D\u043E: ${Object.keys(MODES).join(", ")}`, "error");
        else {
          st.mode = policyCtx.mode = m;
          say(`\u0420\u0435\u0436\u0438\u043C: ${m} \u2014 ${MODES[m]}`);
        }
        break;
      }
      case "grants":
        say(policyCtx.grants.size ? [...policyCtx.grants].join("\n") : "\u041D\u0435\u0442 \u0437\u0430\u043F\u043E\u043C\u043D\u0435\u043D\u043D\u044B\u0445 \u0440\u0430\u0437\u0440\u0435\u0448\u0435\u043D\u0438\u0439");
        break;
      case "audit":
        say(audit.length ? audit.slice(-8).map((a) => `${a.decision.padEnd(5)} ${a.action} ${a.resources[0]?.slice(0, 60) ?? ""} \u2014 ${a.reason}`).join("\n") : "\u0416\u0443\u0440\u043D\u0430\u043B \u043F\u0443\u0441\u0442");
        break;
      case "compact":
        try {
          await engine.compact();
          say("\u041A\u043E\u043D\u0442\u0435\u043A\u0441\u0442 \u0441\u0436\u0430\u0442");
        } catch (e) {
          say(`\u041D\u0435 \u0443\u0434\u0430\u043B\u043E\u0441\u044C \u0441\u0436\u0430\u0442\u044C: ${e?.message ?? e}`, "error");
        }
        break;
      case "new":
        await engine.newSession();
        st.model = engine.model;
        say("\u041D\u043E\u0432\u0430\u044F \u0441\u0435\u0441\u0441\u0438\u044F");
        break;
      case "clear":
        out.write("\x1B[2J\x1B[3J\x1B[H");
        region.reset();
        break;
      case "exit":
      case "quit":
        return cleanup();
      default:
        say(`\u041D\u0435\u0438\u0437\u0432\u0435\u0441\u0442\u043D\u0430\u044F \u043A\u043E\u043C\u0430\u043D\u0434\u0430 /${cmd}. \u0421\u043C. /help`, "error");
    }
    dirty = true;
  }
  function onPermissionKey(ev) {
    const p = st.perms.find((x) => !x.deciding);
    if (!p) return;
    const key = ev.text?.toLowerCase();
    let decision = null;
    if (key === "y") decision = "once";
    else if (key === "d") {
      p.expanded = !p.expanded;
      return;
    } else if (key === "a" && grantPattern(p)) decision = "always";
    else if (key === "n" || ev.name === "escape") decision = "reject";
    if (!decision) return;
    p.deciding = true;
    if (decision === "always") {
      policyCtx.grants.add(grantKey(p.action, grantPattern(p)));
      decision = "once";
    }
    st.perms = st.perms.filter((x) => x !== p);
    engine.reply(p.id, decision, decision === "reject" ? "\u041E\u0442\u043A\u043B\u043E\u043D\u0435\u043D\u043E \u043F\u043E\u043B\u044C\u0437\u043E\u0432\u0430\u0442\u0435\u043B\u0435\u043C" : void 0).catch(() => {
    });
  }
  process.stdin.on("data", (chunk) => {
    for (const ev of parse(chunk)) {
      dirty = true;
      if (ev.name === "ctrl-c") {
        if (st.running) engine.interrupt();
        else if (editor.text) editor.set("");
        else if (performance.now() - lastCtrlC < 1500) return cleanup();
        else say("\u0415\u0449\u0451 \u0440\u0430\u0437 Ctrl+C \u0434\u043B\u044F \u0432\u044B\u0445\u043E\u0434\u0430"), lastCtrlC = performance.now();
        continue;
      }
      if (st.perms.length) {
        onPermissionKey(ev);
        continue;
      }
      if (ev.name === "ctrl-d" && !editor.text) return cleanup();
      if (ev.name === "escape") {
        if (st.running) engine.interrupt();
        continue;
      }
      if (ev.name === "ctrl-l") {
        out.write("\x1B[2J\x1B[3J\x1B[H");
        region.reset();
        continue;
      }
      if (editor.key(ev) === "submit") onSubmit();
    }
  });
  out.on("resize", () => dirty = true);
  process.on("SIGTERM", cleanup);
  process.on("SIGHUP", cleanup);
  process.on("uncaughtException", async (e) => {
    region.clear();
    console.error("\u041A\u0440\u0438\u0442\u0438\u0447\u0435\u0441\u043A\u0430\u044F \u043E\u0448\u0438\u0431\u043A\u0430:", e);
    await cleanup();
  });
}
