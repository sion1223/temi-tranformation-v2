// temi remote-control relay (Supabase Edge Function, deployed with verify_jwt=false).
//
// Two kinds of callers, neither of which uses Supabase Auth:
//  - operators (the GitHub Pages console) send an access code issued by an admin;
//  - the temi app sends its device token and long-polls for queued commands.
// Only SHA-256 hashes of codes and tokens are stored. Every command is validated here
// and validated again on the robot, which also applies its own on-site safety rules.
import { createClient } from "jsr:@supabase/supabase-js@2";

type Scope = "speak" | "volume" | "head" | "move" | "delivery" | "admin";
type Args = Record<string, unknown>;

interface CommandSpec {
  /** null: every valid code may send it (view-only codes included). */
  scope: Scope | null;
  parse(args: Args): Args;
}

interface Operator {
  id: string;
  robot_id: string;
  label: string;
  scopes: Scope[];
  expires_at: string | null;
  revoked_at: string | null;
  last_used_at: string | null;
}

const ALL_SCOPES: Scope[] = ["speak", "volume", "head", "move", "delivery", "admin"];
const ALLOWED_ORIGINS = new Set(["https://sion1223.github.io"]);
const LOCAL_ORIGIN = /^http:\/\/(localhost|127\.0\.0\.1)(:\d{1,5})?$/;

const ROBOT_WAIT_MS = 20_000;
const WATCH_WAIT_MS = 20_000;
const ROBOT_ONLINE_MS = 45_000;
const MAX_BODY_CHARS = 32 * 1024;
const MAX_STATE_CHARS = 16 * 1024;
const CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const CODE_PATTERN = /^[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{20}$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

class HttpError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
  }
}

function serviceKey(): string {
  const legacy = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if (legacy) return legacy;
  const keys = Deno.env.get("SUPABASE_SECRET_KEYS");
  if (keys) {
    const parsed = JSON.parse(keys) as Record<string, string>;
    const value = parsed.default ?? Object.values(parsed)[0];
    if (value) return value;
  }
  throw new Error("Supabase service key is not available to the function.");
}

const db = createClient(Deno.env.get("SUPABASE_URL")!, serviceKey(), {
  auth: { persistSession: false, autoRefreshToken: false },
});

// ---------------------------------------------------------------------------
// Command schema. Keep in sync with RemoteCommand.kt in the temi app.
// ---------------------------------------------------------------------------

function expectKeys(args: Args, allowed: string[]) {
  const extra = Object.keys(args).filter((key) => !allowed.includes(key));
  if (extra.length) throw new HttpError(400, "invalid_args", `허용되지 않은 값입니다: ${extra.join(", ")}`);
}

function text(value: unknown, name: string, max: number): string {
  if (typeof value !== "string") throw new HttpError(400, "invalid_args", `${name}을(를) 입력해 주세요.`);
  const trimmed = value.trim();
  if (!trimmed) throw new HttpError(400, "invalid_args", `${name}을(를) 입력해 주세요.`);
  if ([...trimmed].length > max) throw new HttpError(400, "invalid_args", `${name}은(는) ${max}자 이하여야 합니다.`);
  // deno-lint-ignore no-control-regex
  if (/[\u0000-\u001f\u007f]/.test(trimmed)) {
    throw new HttpError(400, "invalid_args", `${name}에 제어 문자를 넣을 수 없습니다.`);
  }
  return trimmed;
}

function integer(value: unknown, name: string, min: number, max: number): number {
  if (typeof value !== "number" || !Number.isInteger(value) || value < min || value > max) {
    throw new HttpError(400, "invalid_args", `${name}은(는) ${min}~${max} 사이의 정수여야 합니다.`);
  }
  return value;
}

function bool(value: unknown, name: string): boolean {
  if (typeof value !== "boolean") throw new HttpError(400, "invalid_args", `${name} 값이 올바르지 않습니다.`);
  return value;
}

const noArgs = (scope: Scope | null): CommandSpec => ({
  scope,
  parse(args) {
    expectKeys(args, []);
    return {};
  },
});

const COMMANDS: Record<string, CommandSpec> = {
  stop: noArgs(null),
  refresh: noArgs(null),
  speak: {
    scope: "speak",
    parse(args) {
      expectKeys(args, ["text"]);
      return { text: text(args.text, "말할 내용", 200) };
    },
  },
  ask_school: {
    scope: "speak",
    parse(args) {
      expectKeys(args, ["question"]);
      return { question: text(args.question, "질문", 300) };
    },
  },
  volume: {
    scope: "volume",
    parse(args) {
      expectKeys(args, ["action", "level"]);
      const action = args.action;
      if (action === "up" || action === "down") {
        if (args.level !== undefined) throw new HttpError(400, "invalid_args", "올림·내림에는 단계를 넣지 않습니다.");
        return { action };
      }
      if (action === "set") return { action, level: integer(args.level, "음량", 0, 10) };
      throw new HttpError(400, "invalid_args", "음량 명령은 up, down, set 중 하나여야 합니다.");
    },
  },
  head_angle: {
    scope: "head",
    parse(args) {
      expectKeys(args, ["degrees"]);
      return { degrees: integer(args.degrees, "머리 각도", -30, 50) };
    },
  },
  head_release: noArgs("head"),
  track_user: {
    scope: "head",
    parse(args) {
      expectKeys(args, ["enabled"]);
      return { enabled: bool(args.enabled, "사람 추적") };
    },
  },
  go_home: noArgs("move"),
  go_to: {
    scope: "move",
    parse(args) {
      expectKeys(args, ["location"]);
      return { location: text(args.location, "위치 이름", 60) };
    },
  },
  delivery_start: {
    scope: "delivery",
    parse(args) {
      expectKeys(args, ["adjustToPerson"]);
      return { adjustToPerson: args.adjustToPerson === undefined ? false : bool(args.adjustToPerson, "사람 찾기") };
    },
  },
  delivery_confirm: noArgs("delivery"),
  delivery_skip: noArgs("delivery"),
  delivery_retry: noArgs("delivery"),
  delivery_return: noArgs("delivery"),
  delivery_cancel: noArgs("delivery"),
  basket_lock: noArgs("delivery"),
};

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function corsHeaders(origin: string | null): Record<string, string> {
  if (!origin || !(ALLOWED_ORIGINS.has(origin) || LOCAL_ORIGIN.test(origin))) return {};
  return {
    "Access-Control-Allow-Origin": origin,
    "Access-Control-Allow-Headers": "authorization, content-type",
    "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
    "Access-Control-Max-Age": "600",
    Vary: "Origin",
  };
}

function json(body: unknown, status: number, headers: Record<string, string>): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...headers, "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
  });
}

function routePath(url: string): string {
  const path = new URL(url).pathname;
  const index = path.indexOf("/temi-remote");
  const route = index >= 0 ? path.slice(index + "/temi-remote".length) : path;
  return route.replace(/\/+$/, "") || "/";
}

async function readBody(req: Request): Promise<Args> {
  const raw = await req.text();
  if (raw.length > MAX_BODY_CHARS) throw new HttpError(413, "too_large", "요청이 너무 큽니다.");
  if (!raw.trim()) return {};
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new HttpError(400, "invalid_json", "JSON 형식이 올바르지 않습니다.");
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new HttpError(400, "invalid_json", "요청 본문은 JSON 객체여야 합니다.");
  }
  return parsed as Args;
}

function bearer(req: Request): string {
  const header = req.headers.get("authorization") ?? "";
  return header.toLowerCase().startsWith("bearer ") ? header.slice(7).trim() : "";
}

async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

function normalizeCode(raw: string): string | null {
  const code = raw.toUpperCase().replace(/[\s-]/g, "");
  return CODE_PATTERN.test(code) ? code : null;
}

function generateCode(): string {
  // 256 is a multiple of 32, so masking keeps every character equally likely (100 bits).
  const bytes = crypto.getRandomValues(new Uint8Array(20));
  const chars = [...bytes].map((byte) => CODE_ALPHABET[byte & 31]).join("");
  return chars.match(/.{5}/g)!.join("-");
}

async function waitFor<T>(
  deadline: number,
  signal: AbortSignal,
  intervalMs: number,
  probe: () => Promise<T | null>,
): Promise<T | null> {
  for (;;) {
    const value = await probe();
    if (value !== null) return value;
    if (signal.aborted || Date.now() + intervalMs > deadline) return null;
    await new Promise((resolve) => setTimeout(resolve, intervalMs));
  }
}

function dbError(error: { message?: string }): HttpError {
  switch (error.message) {
    case "operator_invalid":
      return new HttpError(401, "invalid_code", "접근 코드가 없거나 만료·회수되었습니다.");
    case "robot_offline":
      return new HttpError(409, "robot_offline", "temi가 연결되어 있지 않습니다. temi 앱이 켜져 있고 인터넷에 연결됐는지 확인해 주세요.");
    case "rate_limited":
      return new HttpError(429, "rate_limited", "명령을 너무 빠르게 보내고 있습니다. 잠시 후 다시 시도해 주세요.");
    default:
      console.error("temi-remote db error", error.message);
      return new HttpError(500, "server_error", "서버에서 요청을 처리하지 못했습니다.");
  }
}

// ---------------------------------------------------------------------------
// Robot endpoints
// ---------------------------------------------------------------------------

function parseResults(value: unknown) {
  if (value === undefined || value === null) return [];
  if (!Array.isArray(value) || value.length > 20) throw new HttpError(400, "invalid_results", "명령 결과 형식이 올바르지 않습니다.");
  return value.map((item) => {
    const result = item as Args;
    if (
      typeof result?.id !== "number" || !Number.isSafeInteger(result.id) ||
      !["succeeded", "failed", "rejected"].includes(result.status as string)
    ) {
      throw new HttpError(400, "invalid_results", "명령 결과 형식이 올바르지 않습니다.");
    }
    const message = typeof result.message === "string" ? result.message.slice(0, 300) : null;
    return { id: result.id, status: result.status, message };
  });
}

async function robotSync(req: Request, body: Args, claim: boolean) {
  const token = bearer(req);
  if (token.length < 32 || token.length > 128) {
    throw new HttpError(401, "invalid_robot_token", "로봇 토큰이 없거나 형식이 올바르지 않습니다.");
  }
  let state: Args | null = null;
  if (body.state !== undefined && body.state !== null) {
    if (typeof body.state !== "object" || Array.isArray(body.state)) {
      throw new HttpError(400, "invalid_state", "로봇 상태는 JSON 객체여야 합니다.");
    }
    if (JSON.stringify(body.state).length > MAX_STATE_CHARS) {
      throw new HttpError(413, "too_large", "로봇 상태가 너무 큽니다.");
    }
    state = body.state as Args;
  }
  const { data: robotId, error } = await db.rpc("temi_remote_robot_report", {
    p_token_hash: await sha256Hex(token),
    p_state: state,
    p_app_version: typeof body.appVersion === "string" ? body.appVersion.slice(0, 40) : null,
    p_results: parseResults(body.results),
  });
  if (error) throw dbError(error);
  if (!robotId) throw new HttpError(401, "invalid_robot_token", "등록되지 않은 로봇 토큰입니다.");
  if (!claim) return { commands: [], serverTime: new Date().toISOString() };

  const deadline = Date.now() + (body.wait === false ? 0 : ROBOT_WAIT_MS);
  const claimed = await waitFor(deadline, req.signal, 400, async () => {
    const { data, error } = await db.rpc("temi_remote_claim_commands", { p_robot_id: robotId, p_limit: 5 });
    if (error) throw dbError(error);
    return data && data.length ? data : null;
  });
  const commands = (claimed ?? [])
    .sort((a: { id: number }, b: { id: number }) => a.id - b.id)
    .map((row: Args) => ({
      id: row.id,
      type: row.type,
      args: row.args,
      operator: row.operator_label,
      createdAt: row.created_at,
    }));
  return { commands, serverTime: new Date().toISOString() };
}

// ---------------------------------------------------------------------------
// Operator endpoints
// ---------------------------------------------------------------------------

async function authenticateOperator(req: Request): Promise<Operator> {
  const code = normalizeCode(bearer(req));
  if (!code) throw new HttpError(401, "invalid_code", "접근 코드 형식이 올바르지 않습니다. 20자리 코드를 확인해 주세요.");
  const { data, error } = await db
    .from("temi_remote_operators")
    .select("id, robot_id, label, scopes, expires_at, revoked_at, last_used_at")
    .eq("code_hash", await sha256Hex(code))
    .maybeSingle();
  if (error) throw dbError(error);
  const operator = data as Operator | null;
  if (!operator || operator.revoked_at || (operator.expires_at && Date.parse(operator.expires_at) <= Date.now())) {
    throw new HttpError(401, "invalid_code", "접근 코드가 없거나 만료·회수되었습니다.");
  }
  if (!operator.last_used_at || Date.now() - Date.parse(operator.last_used_at) > 60_000) {
    await db.from("temi_remote_operators").update({ last_used_at: new Date().toISOString() }).eq("id", operator.id);
  }
  return operator;
}

async function loadRobot(robotId: string) {
  const { data, error } = await db
    .from("temi_remote_robots")
    .select("id, label, state, app_version, last_seen_at, revision")
    .eq("id", robotId)
    .single();
  if (error) throw dbError(error);
  return data;
}

function publicOperator(operator: Operator) {
  return { id: operator.id, label: operator.label, scopes: operator.scopes, expiresAt: operator.expires_at };
}

async function operatorLogin(req: Request) {
  const operator = await authenticateOperator(req);
  const robot = await loadRobot(operator.robot_id);
  return { operator: publicOperator(operator), robot: { id: robot.id, label: robot.label } };
}

async function operatorWatch(req: Request, body: Args) {
  const operator = await authenticateOperator(req);
  const since = typeof body.since === "number" && Number.isSafeInteger(body.since) ? body.since : -1;
  const deadline = Date.now() + (body.wait === true ? WATCH_WAIT_MS : 0);
  const changed = await waitFor(deadline, req.signal, 700, async () => {
    const { data, error } = await db.from("temi_remote_robots").select("revision").eq("id", operator.robot_id).single();
    if (error) throw dbError(error);
    return data.revision !== since ? data.revision : null;
  });
  const serverTime = new Date().toISOString();
  if (changed === null) return { unchanged: true, revision: since, serverTime };

  const robot = await loadRobot(operator.robot_id);
  const { data: commands, error } = await db
    .from("temi_remote_commands")
    .select("id, operator_label, type, args, status, message, created_at, delivered_at, completed_at")
    .eq("robot_id", operator.robot_id)
    .order("id", { ascending: false })
    .limit(20);
  if (error) throw dbError(error);
  const lastSeen = robot.last_seen_at ? Date.parse(robot.last_seen_at) : 0;
  return {
    revision: robot.revision,
    serverTime,
    operator: publicOperator(operator),
    robot: {
      id: robot.id,
      label: robot.label,
      online: Date.now() - lastSeen < ROBOT_ONLINE_MS,
      lastSeenAt: robot.last_seen_at,
      appVersion: robot.app_version,
      state: robot.state,
    },
    commands,
  };
}

async function operatorCommand(req: Request, body: Args) {
  const operator = await authenticateOperator(req);
  const type = body.type;
  if (typeof type !== "string" || !Object.hasOwn(COMMANDS, type)) {
    throw new HttpError(400, "unknown_command", "지원하지 않는 명령입니다.");
  }
  const spec = COMMANDS[type];
  if (spec.scope && !operator.scopes.includes(spec.scope)) {
    throw new HttpError(403, "forbidden", "이 접근 코드에는 해당 기능 권한이 없습니다.");
  }
  const rawArgs = body.args ?? {};
  if (typeof rawArgs !== "object" || Array.isArray(rawArgs)) throw new HttpError(400, "invalid_args", "명령 값 형식이 올바르지 않습니다.");
  const args = spec.parse(rawArgs as Args);
  const { data, error } = await db.rpc("temi_remote_enqueue", {
    p_operator_id: operator.id,
    p_type: type,
    p_args: args,
    p_supersede_pending: type === "stop",
  });
  if (error) throw dbError(error);
  // Keep a 30-day audit trail; older rows are not needed by the console.
  await db
    .from("temi_remote_commands")
    .delete()
    .eq("robot_id", operator.robot_id)
    .lt("created_at", new Date(Date.now() - 30 * 86_400_000).toISOString());
  return { command: { id: data.id, type: data.type, status: data.status, createdAt: data.created_at } };
}

// ---------------------------------------------------------------------------
// Admin endpoints (access-code management)
// ---------------------------------------------------------------------------

async function authenticateAdmin(req: Request): Promise<Operator> {
  const operator = await authenticateOperator(req);
  if (!operator.scopes.includes("admin")) throw new HttpError(403, "forbidden", "관리자 권한이 있는 접근 코드가 필요합니다.");
  return operator;
}

async function listOperators(req: Request) {
  const admin = await authenticateAdmin(req);
  const { data, error } = await db
    .from("temi_remote_operators")
    .select("id, label, scopes, created_at, expires_at, revoked_at, last_used_at")
    .eq("robot_id", admin.robot_id)
    .order("created_at", { ascending: false })
    .limit(100);
  if (error) throw dbError(error);
  return { operators: data.map((row: { id: string }) => ({ ...row, self: row.id === admin.id })) };
}

async function createOperator(req: Request, body: Args) {
  const admin = await authenticateAdmin(req);
  expectKeys(body, ["label", "scopes", "expiresInDays"]);
  const label = text(body.label, "이름", 40);
  if (!Array.isArray(body.scopes) || body.scopes.some((scope) => !ALL_SCOPES.includes(scope as Scope))) {
    throw new HttpError(400, "invalid_args", "권한 목록이 올바르지 않습니다.");
  }
  const scopes = ALL_SCOPES.filter((scope) => (body.scopes as unknown[]).includes(scope));
  const expiresInDays = body.expiresInDays === null || body.expiresInDays === undefined
    ? null
    : integer(body.expiresInDays, "유효 기간(일)", 1, 365);
  const code = generateCode();
  const { data, error } = await db
    .from("temi_remote_operators")
    .insert({
      robot_id: admin.robot_id,
      label,
      scopes,
      code_hash: await sha256Hex(code.replace(/-/g, "")),
      created_by: admin.id,
      expires_at: expiresInDays ? new Date(Date.now() + expiresInDays * 86_400_000).toISOString() : null,
    })
    .select("id, label, scopes, created_at, expires_at")
    .single();
  if (error) throw dbError(error);
  // The plain code is returned exactly once and never stored.
  return { operator: data, code };
}

async function revokeOperator(req: Request, body: Args) {
  const admin = await authenticateAdmin(req);
  expectKeys(body, ["id"]);
  if (typeof body.id !== "string" || !UUID_PATTERN.test(body.id)) throw new HttpError(400, "invalid_args", "회수할 코드를 선택해 주세요.");
  if (body.id === admin.id) throw new HttpError(400, "invalid_args", "지금 사용 중인 관리자 코드는 회수할 수 없습니다.");
  const { data, error } = await db
    .from("temi_remote_operators")
    .update({ revoked_at: new Date().toISOString() })
    .eq("id", body.id)
    .eq("robot_id", admin.robot_id)
    .is("revoked_at", null)
    .select("id")
    .maybeSingle();
  if (error) throw dbError(error);
  if (!data) throw new HttpError(404, "not_found", "이미 회수되었거나 없는 코드입니다.");
  return { revoked: data.id };
}

// ---------------------------------------------------------------------------

Deno.serve(async (req) => {
  const origin = req.headers.get("origin");
  const cors = corsHeaders(origin);
  if (req.method === "OPTIONS") {
    return new Response(null, { status: Object.keys(cors).length ? 204 : 403, headers: cors });
  }
  try {
    if (origin && !Object.keys(cors).length) throw new HttpError(403, "origin_not_allowed", "허용되지 않은 웹 주소입니다.");
    const path = routePath(req.url);
    if (req.method === "GET" && path === "/health") return json({ ok: true }, 200, cors);
    if (req.method !== "POST") throw new HttpError(405, "method_not_allowed", "POST 요청만 지원합니다.");
    const body = await readBody(req);
    switch (path) {
      case "/robot/poll":
        return json(await robotSync(req, body, true), 200, cors);
      case "/robot/report":
        return json(await robotSync(req, body, false), 200, cors);
      case "/operator/login":
        return json(await operatorLogin(req), 200, cors);
      case "/operator/watch":
        return json(await operatorWatch(req, body), 200, cors);
      case "/operator/command":
        return json(await operatorCommand(req, body), 200, cors);
      case "/admin/operators":
        return json(await listOperators(req), 200, cors);
      case "/admin/operators/create":
        return json(await createOperator(req, body), 200, cors);
      case "/admin/operators/revoke":
        return json(await revokeOperator(req, body), 200, cors);
      default:
        throw new HttpError(404, "not_found", "없는 주소입니다.");
    }
  } catch (cause) {
    const error = cause instanceof HttpError
      ? cause
      : (console.error("temi-remote unexpected error", cause instanceof Error ? cause.message : cause),
        new HttpError(500, "server_error", "서버에서 요청을 처리하지 못했습니다."));
    return json({ error: { code: error.code, message: error.message } }, error.status, cors);
  }
});
