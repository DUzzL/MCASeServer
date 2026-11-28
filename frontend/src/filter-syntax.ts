// Client side model of the filter text syntax (same grammar as FilterParser on the server): a small tree of groups and
// conditions, a text generator and a lenient parser that turns text back into the tree. The server is the authority:
// this parser only has to represent what the tree builder can show. It does not validate values. Pure code without DOM
// or i18n, so it can be unit-tested with node.
//
//   expr  := item (OP item)*          OP := AND | OR
//   item  := ['!'] '(' expr ')' | Type Comparator Value

export type Operator = "AND" | "OR";

export interface ConditionNode {
  kind: "condition";
  /** Query name of the filter type, for example "InhabitedTime". */
  type: string;
  /** Query spelling of the comparator, for example ">=". */
  comparator: string;
  /** The value without quotes or escapes. */
  value: string;
}

export interface Term {
  /** Joins this term to the previous one; ignored (always AND) for the first term of a group. */
  operator: Operator;
  node: FilterNode;
}

export interface GroupNode {
  kind: "group";
  negated: boolean;
  terms: Term[];
}

export type FilterNode = ConditionNode | GroupNode;

export type ValueFormat = "number" | "text" | "reference";

export interface FilterTypeInfo {
  name: string;
  format: ValueFormat;
  comparators: readonly string[];
}

const NUMERIC = ["=", "!=", ">", "<", ">=", "<="] as const;
const EQUALITY = ["=", "!="] as const;

/** Filter types the builder offers, in display order, with the comparators the server accepts for each. */
export const FILTER_TYPES: readonly FilterTypeInfo[] = [
  { name: "InhabitedTime", format: "number", comparators: NUMERIC },
  { name: "LastUpdate", format: "number", comparators: NUMERIC },
  { name: "Timestamp", format: "number", comparators: NUMERIC },
  { name: "DataVersion", format: "number", comparators: NUMERIC },
  { name: "xPos", format: "number", comparators: NUMERIC },
  { name: "yPos", format: "number", comparators: NUMERIC },
  { name: "zPos", format: "number", comparators: NUMERIC },
  { name: "Palette", format: "text", comparators: ["contains", "!contains", "intersects", "=", "!="] },
  { name: "Biome", format: "text", comparators: ["contains", "!contains", "intersects"] },
  { name: "Entities", format: "text", comparators: ["contains", "!contains", "intersects"] },
  { name: "Structures", format: "text", comparators: ["contains", "!contains", "intersects"] },
  { name: "#Entities", format: "number", comparators: NUMERIC },
  { name: "#ProtoEntities", format: "number", comparators: NUMERIC },
  { name: "#TileEntities", format: "number", comparators: NUMERIC },
  { name: "Status", format: "text", comparators: EQUALITY },
  { name: "Compression", format: "text", comparators: EQUALITY },
  { name: "LightPopulated", format: "number", comparators: EQUALITY },
  { name: "Circle", format: "text", comparators: ["contains", "!contains"] },
  { name: "Border", format: "number", comparators: NUMERIC },
  { name: "PlayerLocation", format: "reference", comparators: ["contains", "!contains"] },
  { name: "PlayerSpawn", format: "reference", comparators: ["contains", "!contains"] },
  { name: "Selection", format: "reference", comparators: EQUALITY },
];

export const OPERATORS: readonly Operator[] = ["AND", "OR"];

/** Deepest group nesting the server accepts. */
export const MAX_DEPTH = 32;

export function typeInfo(name: string): FilterTypeInfo | undefined {
  return FILTER_TYPES.find((t) => t.name === name);
}

export function emptyGroup(negated = false): GroupNode {
  return { kind: "group", negated, terms: [] };
}

/** A fresh condition row; its value is empty, so it is not valid until the user fills it in. */
export function newCondition(type = "InhabitedTime"): ConditionNode {
  const info = typeInfo(type) ?? FILTER_TYPES[0];
  return { kind: "condition", type: info?.name ?? type, comparator: info?.comparators[0] ?? "=", value: "" };
}

// ------------------------------------------------------------------ text generation

function isUnquotedChar(c: string): boolean {
  return /^[A-Za-z0-9,+:-]$/.test(c);
}

/** The value as written in filter text: bare if possible, double-quoted (escaping backslash and quote) otherwise. */
export function formatValue(value: string): string {
  if (value !== "" && [...value].every(isUnquotedChar)) return value;
  return '"' + value.replace(/[\\"]/g, "\\$&") + '"';
}

function formatGroup(group: GroupNode, root: boolean): string {
  let body = "";
  group.terms.forEach((term, index) => {
    if (index > 0) body += " " + term.operator + " ";
    body += term.node.kind === "group" ? formatGroup(term.node, false) : term.node.type + " " + term.node.comparator + " " + formatValue(term.node.value);
  });
  if (!group.negated && root) return body;
  return (group.negated ? "!(" : "(") + body + ")";
}

/** Filter text of a tree. An empty root gives the empty text (which matches every chunk). */
export function generateFilter(root: GroupNode): string {
  return formatGroup(root, true);
}

// ------------------------------------------------------------------ parsing

export type ParseFailure = "syntax" | "type" | "comparator" | "depth";

export type ParseResult = { ok: true; root: GroupNode } | { ok: false; position: number; reason: ParseFailure };

/** Whitespace as Java's Character.isWhitespace sees it (the server splits tokens with it). */
function isWhitespace(c: string): boolean {
  if (c === " " || c === " " || c === " " || c === "﻿") return false;
  return /\s/.test(c) || (c >= "\u001c" && c <= "\u001f");
}

class Failure extends Error {
  constructor(
    readonly position: number,
    readonly reason: ParseFailure,
  ) {
    super(reason);
  }
}

class Parser {
  pos = 0;

  constructor(private readonly text: string) {}

  private hasNext(): boolean {
    return this.pos < this.text.length;
  }

  private current(): string {
    return this.text.charAt(this.pos);
  }

  private skipWhitespace(): void {
    while (this.hasNext() && isWhitespace(this.current())) this.pos++;
  }

  /** Reads up to the next whitespace. */
  private simpleToken(): string {
    const start = this.pos;
    while (this.hasNext() && !isWhitespace(this.current())) this.pos++;
    return this.text.substring(start, this.pos);
  }

  parseGroup(depth: number): GroupNode {
    if (depth > MAX_DEPTH) throw new Failure(this.pos, "depth");
    const terms: Term[] = [];
    this.skipWhitespace();
    let first = true;
    while (this.hasNext() && this.current() !== ")") {
      let operator: Operator = "AND";
      if (first) {
        first = false;
      } else {
        const start = this.pos;
        const token = this.simpleToken();
        if (token !== "AND" && token !== "OR") throw new Failure(start, "syntax");
        operator = token;
      }
      this.skipWhitespace();
      if (!this.hasNext()) throw new Failure(this.pos, "syntax");
      let negated = false;
      const negationPos = this.pos;
      if (this.current() === "!") {
        negated = true;
        this.pos++;
        this.skipWhitespace();
        if (!this.hasNext()) throw new Failure(this.pos, "syntax");
      }
      if (this.current() === "(") {
        this.pos++;
        const inner = this.parseGroup(depth + 1);
        this.skipWhitespace();
        if (!this.hasNext() || this.current() !== ")") throw new Failure(this.pos, "syntax");
        this.pos++;
        terms.push({ operator, node: { kind: "group", negated, terms: inner.terms } });
        this.skipWhitespace();
        continue;
      }
      if (negated) throw new Failure(negationPos, "syntax");
      terms.push({ operator, node: this.parseCondition() });
      this.skipWhitespace();
    }
    return { kind: "group", negated: false, terms };
  }

  private parseCondition(): ConditionNode {
    const typeStart = this.pos;
    const typeName = this.simpleToken();
    const info = typeInfo(typeName);
    if (info === undefined) throw new Failure(typeStart, "type");
    this.skipWhitespace();
    const comparatorStart = this.pos;
    const comparator = this.simpleToken();
    if (!info.comparators.includes(comparator)) throw new Failure(comparatorStart, "comparator");
    this.skipWhitespace();
    const valueStart = this.pos;
    let value: string;
    if (this.hasNext() && this.current() === '"') {
      value = this.parseQuoted();
    } else {
      const start = this.pos;
      while (this.hasNext() && isUnquotedChar(this.current())) this.pos++;
      value = this.text.substring(start, this.pos);
      if (value === "") throw new Failure(valueStart, "syntax");
    }
    return { kind: "condition", type: info.name, comparator, value };
  }

  private parseQuoted(): string {
    const open = this.pos;
    this.pos++;
    let value = "";
    let escape = false;
    while (this.hasNext()) {
      const c = this.text.charAt(this.pos++);
      if (escape) {
        if (c !== "\\" && c !== '"') throw new Failure(this.pos - 1, "syntax");
        value += c;
        escape = false;
      } else if (c === "\\") {
        escape = true;
      } else if (c === '"') {
        return value;
      } else {
        value += c;
      }
    }
    throw new Failure(open, "syntax");
  }

  atEnd(): boolean {
    return !this.hasNext();
  }
}

/**
 * Parses filter text into a tree. Fails (without a message the user should read) when the text is not valid or uses
 * something the builder cannot show; the caller then keeps the text as it is and lets the server explain the problem.
 */
export function parseFilter(text: string): ParseResult {
  const parser = new Parser(text);
  try {
    const root = parser.parseGroup(0);
    if (!parser.atEnd()) return { ok: false, position: parser.pos, reason: "syntax" };
    return { ok: true, root };
  } catch (e) {
    if (e instanceof Failure) return { ok: false, position: e.position, reason: e.reason };
    throw e;
  }
}

/** Deep copy of a tree. */
export function cloneTree(group: GroupNode): GroupNode {
  return {
    kind: "group",
    negated: group.negated,
    terms: group.terms.map((term) => ({
      operator: term.operator,
      node: term.node.kind === "group" ? cloneTree(term.node) : { ...term.node },
    })),
  };
}

// ------------------------------------------------------------------ error display

export interface ErrorSnippet {
  /** One line of the text around the position (control characters replaced by spaces). */
  line: string;
  /** Index in `line` of the character the position points at. */
  caret: number;
}

/** A short excerpt of the text around an error position, for showing a caret under the offending character. */
export function errorSnippet(text: string, position: number, radius = 30): ErrorSnippet {
  const at = Math.max(0, Math.min(position, text.length));
  const start = Math.max(0, at - radius);
  const end = Math.min(text.length, at + radius);
  const middle = text.substring(start, end).replace(/[\u0000-\u001f\u007f\u2028\u2029]/g, " ");
  const prefix = start > 0 ? "…" : "";
  const suffix = end < text.length ? "…" : "";
  return { line: prefix + middle + suffix, caret: at - start + prefix.length };
}

/** End (exclusive) of the token that starts at the position, at least one character long where possible. */
export function tokenEnd(text: string, position: number): number {
  const start = Math.max(0, Math.min(position, text.length));
  let end = start;
  while (end < text.length && !isWhitespace(text.charAt(end))) end++;
  return end === start ? Math.min(text.length, start + 1) : end;
}
