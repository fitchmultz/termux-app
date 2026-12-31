import { execFileSync } from "node:child_process";
import { closeSync, lstatSync, openSync, readFileSync, readSync } from "node:fs";
import { basename, dirname, extname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { inspect, TextDecoder } from "node:util";
import { CST, isAlias, isMap, isNode, isScalar, isSeq, LineCounter, parseDocument } from "yaml";

const MAX_HEREDOC_LINES = 15;
const ACTION_PIN = /^[\w.-]+\/[\w.-]+(?:\/[\w./-]+)?@[0-9a-fA-F]{40}$/u;
const IMAGE_PIN = /^[^@\s]+@sha256:[0-9a-fA-F]{64}$/u;
const DOCKERFILE = /^dockerfile(?:\..*)?$/iu;

// Match shell tokens only outside quoted strings and arithmetic expressions.
const SHELL_TOKEN = /\$\(\(|\$\(|\(\(|<<<|<<|\\.|\$?'|["`#()]|\\$/gu;
const SHELL_SHEBANG =
  /^#!\s*(?:\/usr\/bin\/env\s+(?:-S\s+)?)?(?:[^\s]*\/)?(?:sh|bash|dash)(?:\s|$)/u;
const DELIMITER_PREFIX = /-?[ \t]*/uy;
// A delimiter can combine single-quoted, double-quoted, escaped, and unquoted parts.
const DELIMITER_PART = /'([^']*)'|"((?:[^"\\]|\\.)*)"|\\(.)|([^ \t'"\\<>&;|()]+)/uy;
const UTF8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

/** @typedef {[line: number, message: string]} Diagnostic */
/** @typedef {{ word: string, stripTabs: boolean }} Heredoc */

/** @param {string} source */
function splitLines(source) {
  const lines = source.split(/\r\n?|\n/u);
  if (lines.at(-1) === "") {
    lines.pop();
  }
  return lines;
}

/** @param {string} part @param {string | undefined} context @param {string[]} contexts */
function trackContext(part, context, contexts) {
  if (context === "$'") {
    if (part === "'") {
      contexts.pop();
    }
  } else if (context === "arithmetic") {
    trackArithmetic(part, contexts);
  } else if (part === context) {
    contexts.pop();
  } else if (part === "$((" || (part === "((" && context !== '"')) {
    contexts.push("arithmetic", "arithmetic");
  } else if (part === "$(" || part === "`") {
    contexts.push(part === "$(" ? ")" : "`");
  } else if (context !== '"' && ["(", "'", "$'", '"'].includes(part)) {
    contexts.push(part === "(" ? ")" : part);
  } else {
    return context === '"';
  }
  return true;
}

/** @param {string} part @param {string[]} contexts */
function trackArithmetic(part, contexts) {
  if (part === "(") {
    contexts.push("arithmetic");
  } else if (part === "$((" || part === "((") {
    contexts.push("arithmetic", "arithmetic");
  } else if (part === ")") {
    contexts.pop();
  }
}

/** @param {string} line @param {number} offset */
function heredocDelimiter(line, offset) {
  DELIMITER_PREFIX.lastIndex = offset;
  const stripTabs = DELIMITER_PREFIX.exec(line)?.[0].startsWith("-") ?? false;
  const start = DELIMITER_PREFIX.lastIndex;
  DELIMITER_PART.lastIndex = start;
  let end = start;
  let word = "";
  for (
    let segment = DELIMITER_PART.exec(line);
    segment !== null;
    segment = DELIMITER_PART.exec(line)
  ) {
    word +=
      segment[1] ?? segment[2]?.replaceAll(/\\(["\\])/gu, "$1") ?? segment[3] ?? segment[4] ?? "";
    end = DELIMITER_PART.lastIndex;
  }
  return end === start ? undefined : { word, stripTabs, end };
}

/**
 * @param {string} line
 * @param {string[]} contexts
 * @returns {{ headers: Heredoc[], continued: boolean }}
 */
function heredocHeaders(line, contexts) {
  /** @type {Heredoc[]} */
  const headers = [];
  SHELL_TOKEN.lastIndex = 0;
  for (let match = SHELL_TOKEN.exec(line); match !== null; match = SHELL_TOKEN.exec(line)) {
    const part = match[0];
    const context = contexts.at(-1);
    if (context === "'") {
      // A backslash is literal inside an ordinary single-quoted string.
      if (part.endsWith("'")) {
        contexts.pop();
      }
      continue;
    }
    if (part === "\\") {
      return { headers, continued: true };
    }
    if (part.startsWith("\\") || trackContext(part, context, contexts)) {
      continue;
    }
    if (
      part === "#" &&
      (match.index === 0 || " \t;&|()<>".includes(line.charAt(match.index - 1)))
    ) {
      break;
    }
    if (part === "<<") {
      const delimiter = heredocDelimiter(line, SHELL_TOKEN.lastIndex);
      if (delimiter !== undefined) {
        SHELL_TOKEN.lastIndex = delimiter.end;
        headers.push(delimiter);
      }
    }
  }
  return { headers, continued: false };
}

/** @param {string} source @param {number} start @returns {Generator<Diagnostic>} */
function* heredocErrors(source, start = 1) {
  const contexts = [""];
  /** @type {(Heredoc & { header: number })[]} */
  const pending = [];
  let body = start;
  let continued = false;
  for (const [index, line] of splitLines(source).entries()) {
    const number = start + index;
    const next = pending[0];
    if (next !== undefined && !continued) {
      const candidate = next.stripTabs ? line.replace(/^\t+/u, "") : line;
      if (candidate === next.word) {
        pending.shift();
        if (number - body > MAX_HEREDOC_LINES) {
          yield [
            next.header,
            `heredoc ${inspect(next.word)} has ${number - body} body lines (max ${MAX_HEREDOC_LINES}); extract it to a linted file`,
          ];
        }
        body = number + 1;
      }
    } else {
      const result = heredocHeaders(line, contexts);
      continued = result.continued;
      for (const header of result.headers) {
        pending.push({ ...header, header: number });
      }
      body = number + 1;
    }
  }
  for (const { word, header } of pending) {
    yield [header, `heredoc ${inspect(word)} has no closing delimiter`];
  }
}

/** @param {unknown} node @param {string} key */
function field(node, key) {
  return isMap(node) ? node.get(key, true) : undefined;
}

/** @param {string} value */
function isLocalDockerfile(value) {
  return !value.toLowerCase().startsWith("docker://") && DOCKERFILE.test(basename(value));
}

/** @param {string} source @param {boolean} workflow @returns {Diagnostic[]} */
function yamlErrors(source, workflow) {
  const counter = new LineCounter();
  const doc = parseDocument(source, { lineCounter: counter, keepSourceTokens: true });
  if (doc.errors.length > 0) {
    return doc.errors.map((error) => [counter.linePos(error.pos[0]).line, error.message]);
  }
  /** @type {Diagnostic[]} */
  const errors = [];

  /** @param {unknown} node */
  function resolve(node) {
    if (isAlias(node)) {
      const resolved = node.resolve(doc);
      const offset = node.range?.[0];
      if (resolved === undefined && offset !== undefined) {
        errors.push([
          counter.linePos(offset).line,
          `unresolved YAML alias ${inspect(node.source)}`,
        ]);
      }
      return resolved;
    }
    return node;
  }

  /** @param {"uses" | "container" | "image"} key @param {unknown} node @param {boolean} [dockerAction] */
  function checkPin(key, node, dockerAction = false) {
    const offset = isNode(node) ? node.range?.[0] : undefined;
    const scalar = resolve(node);
    if (offset === undefined || !isScalar(scalar) || scalar.source === undefined) {
      return;
    }
    const value = scalar.source;
    const line = counter.linePos(offset).line;
    if (key === "uses") {
      if (!(value.startsWith("./") && value.length > 2) && !ACTION_PIN.test(value)) {
        errors.push([line, `pin action ${inspect(value)} to a full 40-hex commit SHA`]);
      }
    } else {
      if (!IMAGE_PIN.test(value) && !(dockerAction && isLocalDockerfile(value))) {
        const label = key === "container" ? "container image" : "image";
        errors.push([line, `pin ${label} ${inspect(value)} to an @sha256:<64-hex> digest`]);
      }
    }
  }

  /** @param {unknown} steps */
  function checkSteps(steps) {
    const seq = resolve(steps);
    if (!isSeq(seq)) {
      return;
    }
    for (const item of seq.items) {
      const step = resolve(item);
      checkPin("uses", field(step, "uses"));
      const run = resolve(field(step, "run"));
      if (
        !isScalar(run) ||
        run.srcToken?.type !== "block-scalar" ||
        typeof run.value !== "string"
      ) {
        continue;
      }
      const token = run.srcToken;
      const [header, ...rest] = token.props;
      const body =
        header?.type === "block-scalar-header" && header.source.startsWith(">")
          ? // Keep physical lines for the heredoc check, even in a folded block.
            CST.resolveAsScalar({
              ...token,
              props: [{ ...header, source: `|${header.source.slice(1)}` }, ...rest],
            }).value
          : run.value;
      errors.push(...heredocErrors(body, counter.linePos(token.offset).line + 1));
    }
  }

  /** @param {"container" | "image"} key @param {unknown} node */
  function checkContainer(key, node) {
    const container = resolve(node);
    if (isMap(container)) {
      checkPin("image", field(container, "image"));
    } else if (isScalar(container)) {
      checkPin(key, node);
    }
  }

  if (!workflow) {
    const runs = resolve(field(doc.contents, "runs"));
    const using = resolve(field(runs, "using"));
    const kind = isScalar(using) ? using.source?.toLowerCase() : undefined;
    if (kind === "composite") {
      checkSteps(field(runs, "steps"));
    } else if (kind === "docker") {
      checkPin("image", field(runs, "image"), true);
    }
    return errors;
  }

  const jobs = resolve(field(doc.contents, "jobs"));
  if (!isMap(jobs)) {
    return errors;
  }
  for (const { value } of jobs.items) {
    const job = resolve(value);
    checkPin("uses", field(job, "uses"));
    checkContainer("container", field(job, "container"));
    const services = resolve(field(job, "services"));
    if (isMap(services)) {
      for (const service of services.items) {
        checkContainer("image", service.value);
      }
    }
    checkSteps(field(job, "steps"));
  }
  return errors;
}

/** @param {string} root @param {string} path @param {boolean} needsShebang */
function readWorktreeFile(root, path, needsShebang) {
  let dir = root;
  for (const parent of path.split("/").slice(0, -1)) {
    dir = join(dir, parent);
    if (lstatSync(dir, { throwIfNoEntry: false })?.isDirectory() !== true) {
      return null;
    }
  }
  const file = join(root, path);
  if (lstatSync(file, { throwIfNoEntry: false })?.isFile() !== true) {
    return null;
  }
  if (!needsShebang) {
    return readFileSync(file);
  }
  const fd = openSync(file, "r");
  try {
    return hasShellShebang(fd) ? readFileSync(fd) : null;
  } finally {
    closeSync(fd);
  }
}

/** @param {number} fd */
function hasShellShebang(fd) {
  const chunk = Buffer.alloc(4096);
  // Positional reads leave the descriptor at byte zero for readFileSync.
  for (let offset = 0; offset < 2;) {
    const count = readSync(fd, chunk, offset, 2 - offset, offset);
    if (count === 0) {
      return false;
    }
    offset += count;
  }
  if (chunk.toString("latin1", 0, 2) !== "#!") {
    return false;
  }
  let line = "#!";
  let offset = 2;
  for (;;) {
    const count = readSync(fd, chunk, 0, chunk.length, offset);
    const newline = chunk.subarray(0, count).indexOf(0x0a);
    line += chunk.toString("latin1", 0, newline === -1 ? count : newline);
    if (newline !== -1 || count === 0) {
      return SHELL_SHEBANG.test(line);
    }
    offset += count;
  }
}

/** @param {string} root @param {string} path */
function sourceErrors(root, path) {
  const suffix = extname(path);
  const workflow = dirname(path) === ".github/workflows";
  const yaml =
    (suffix === ".yml" || suffix === ".yaml") &&
    (workflow || (path.startsWith(".github/actions/") && basename(path, suffix) === "action"));
  const shell = suffix === ".sh" || suffix === ".bash";
  if (!yaml && !shell && suffix !== "") {
    return [];
  }
  const bytes = readWorktreeFile(root, path, !yaml && !shell);
  if (bytes === null) {
    return [];
  }
  const source = UTF8.decode(bytes);
  return yaml ? yamlErrors(source, workflow) : heredocErrors(source);
}

function main() {
  const root = fileURLToPath(new URL("../..", import.meta.url));
  try {
    const paths = execFileSync(
      "git",
      ["ls-files", "-z", "--cached", "--others", "--exclude-standard", "--deduplicate"],
      {
        cwd: root,
        encoding: "utf8",
        maxBuffer: Infinity,
      },
    );
    let failed = false;
    for (const path of paths.split("\0")) {
      if (path !== "") {
        for (const [number, error] of sourceErrors(root, path)) {
          process.stderr.write(`${path}:${number}: ${error}\n`);
          failed = true;
        }
      }
    }
    return failed ? 1 : 0;
  } catch (error) {
    process.stderr.write(
      `Cannot check Actions pins and heredocs: ${error instanceof Error ? error.message : inspect(error)}\n`,
    );
    return 1;
  }
}

process.exitCode = main();
