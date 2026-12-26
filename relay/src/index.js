// Cầu nối push của Call Gia đình. Hợp đồng: docs/cau-noi-push.md mục 2.
// Chỉ chuyển gói đã niêm phong: không đọc được nội dung, không lưu và không ghi log token hay gói tin.

const TOKEN = /^[A-Za-z0-9_:-]{20,4096}$/;
const BOX = /^[A-Za-z0-9_-]{40,3400}$/;
const TTLS = new Set([60, 3600, 86400]);
const MAX_BODY = 8192;
const SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const TOKEN_URL = "https://oauth2.googleapis.com/token";
const TIMEOUT_MS = 3500; // tổng đài chờ tối đa 4 giây

let cached = null; // access token, chỉ nằm trong bộ nhớ của isolate

const reply = (status, value) => new Response(JSON.stringify(value), {
  status,
  headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
});
const fail = (status, code) => reply(status, { error: { code } });

const base64url = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const encode = (value) => base64url(new TextEncoder().encode(JSON.stringify(value)));

/** Đọc thân có giới hạn; null khi quá lớn. Không tin Content-Length. */
async function readBody(request) {
  if (!request.body) return "";
  const reader = request.body.getReader();
  const decoder = new TextDecoder();
  let size = 0;
  let text = "";
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return text + decoder.decode();
    size += value.byteLength;
    if (size > MAX_BODY) {
      await reader.cancel();
      return null;
    }
    text += decoder.decode(value, { stream: true });
  }
}

function parse(text) {
  let value;
  try {
    value = JSON.parse(text);
  } catch {
    return null;
  }
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const { token, box, ttl } = value;
  const valid = Object.keys(value).length === 3
    && typeof token === "string" && TOKEN.test(token)
    && typeof box === "string" && BOX.test(box) && TTLS.has(ttl);
  return valid ? { token, box, ttl } : null;
}

async function requestAccess(account) {
  const der = Uint8Array.from(
    atob(account.private_key.replace(/-----[^-]+-----|\s/g, "")), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey(
    "pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const now = Math.floor(Date.now() / 1000);
  const unsigned = `${encode({ alg: "RS256", typ: "JWT" })}.${encode({
    iss: account.client_email, scope: SCOPE, aud: TOKEN_URL, iat: now, exp: now + 3600,
  })}`;
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
  const response = await fetch(TOKEN_URL, {
    method: "POST",
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: `${unsigned}.${base64url(signature)}`,
    }),
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  if (!response.ok) throw new Error("oauth");
  const { access_token: value, expires_in: life } = await response.json();
  if (!value) throw new Error("oauth");
  cached = { value, expires: Date.now() + (life - 120) * 1000 };
  return value;
}

async function access(account) {
  // Không chia sẻ promise giữa các yêu cầu: Workers cấm dùng I/O của yêu cầu khác.
  return cached && cached.expires > Date.now() ? cached.value : requestAccess(account);
}

async function limited(env, request, token) {
  const ip = request.headers.get("CF-Connecting-IP") ?? "unknown";
  const digest = base64url(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token)));
  const checks = await Promise.all([
    env.IP_LIMIT.limit({ key: ip }), env.TOKEN_LIMIT.limit({ key: digest })]);
  return checks.some(({ success }) => !success);
}

async function push(request, env) {
  if (!(request.headers.get("Content-Type") ?? "").startsWith("application/json")) {
    return fail(400, "invalid_request");
  }
  const text = await readBody(request);
  if (text === null) return fail(413, "too_large");
  const body = parse(text);
  if (!body) return fail(400, "invalid_request");
  if (await limited(env, request, body.token)) return fail(429, "rate_limited");

  let account;
  let bearer;
  try {
    account = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT);
    bearer = await access(account);
  } catch {
    console.error("Không lấy được quyền gửi FCM");
    return fail(503, "not_ready");
  }
  let response;
  try {
    response = await fetch(
      `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(account.project_id)}/messages:send`, {
        method: "POST",
        headers: { Authorization: `Bearer ${bearer}`, "Content-Type": "application/json" },
        body: JSON.stringify({ message: {
          token: body.token,
          data: { event: "sealed", v: "1", box: body.box },
          android: { priority: "high", ttl: `${body.ttl}s` },
        } }),
        signal: AbortSignal.timeout(TIMEOUT_MS),
      });
  } catch {
    return fail(502, "fcm_unreachable");
  }
  if (response.ok) return reply(200, { version: 1 });

  const details = (await response.json().catch(() => null))?.error?.details;
  const code = Array.isArray(details) ? details.find((item) => item.errorCode)?.errorCode : undefined;
  if (code === "UNREGISTERED") return fail(410, "unregistered");
  if (response.status === 401) cached = null;
  if (response.status === 429) return fail(429, "rate_limited");
  if (response.status === 400) return fail(400, "invalid_request");
  console.error(`FCM trả ${response.status}`);
  return fail(502, "fcm_error");
}

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (pathname === "/health" && request.method === "GET") return reply(200, { version: 1 });
    if (pathname !== "/v1/push") return fail(404, "not_found");
    if (request.method !== "POST") return fail(405, "method_not_allowed");
    return push(request, env);
  },
};
