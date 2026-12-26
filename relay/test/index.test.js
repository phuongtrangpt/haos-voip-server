import assert from "node:assert/strict";
import { generateKeyPairSync, createVerify } from "node:crypto";
import { beforeEach, test } from "node:test";

const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const account = {
  project_id: "du-an-thu", client_email: "thu@example.com",
  private_key: privateKey.export({ type: "pkcs8", format: "pem" }),
};
const good = { token: "a".repeat(30), box: "b".repeat(60), ttl: 60 };
let calls, fcm, env, worker, serial = 0;

beforeEach(async () => {
  calls = [];
  fcm = () => Response.json({ name: "x" });
  const allow = { limit: async () => ({ success: true }) };
  env = { FIREBASE_SERVICE_ACCOUNT: JSON.stringify(account), IP_LIMIT: allow, TOKEN_LIMIT: allow };
  worker = (await import(`../src/index.js?${serial++}`)).default; // cache token mới cho mỗi bài
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), init });
    return String(url).includes("oauth2")
      ? Response.json({ access_token: "quyen", expires_in: 3600 }) : fcm();
  };
});

const post = (body, headers = { "Content-Type": "application/json" }) => worker.fetch(
  new Request("https://r.example/v1/push", {
    method: "POST", headers, body: typeof body === "string" ? body : JSON.stringify(body) }), env);

test("chuyển gói niêm phong đúng dạng và ký JWT hợp lệ", async () => {
  assert.equal((await post(good)).status, 200);
  const [signature, ...unsigned] = calls[0].init.body.get("assertion").split(".").reverse();
  assert.ok(createVerify("RSA-SHA256").update(unsigned.reverse().join("."))
    .verify(publicKey, signature, "base64url"));
  assert.equal(calls[1].url, "https://fcm.googleapis.com/v1/projects/du-an-thu/messages:send");
  assert.deepEqual(JSON.parse(calls[1].init.body), { message: {
    token: good.token, data: { event: "sealed", v: "1", box: good.box },
    android: { priority: "high", ttl: "60s" } } });
});

test("dùng lại access token cho các lần gửi sau", async () => {
  for (let i = 0; i < 3; i++) assert.equal((await post(good)).status, 200);
  assert.equal(calls.filter(({ url }) => url.includes("oauth2")).length, 1);
});

test("từ chối dữ liệu sai mà không gọi Google", async () => {
  const bad = ["{", "null", "[]", {}, { ...good, ttl: 61 }, { ...good, ttl: "60" },
    { ...good, box: "{\"event\":\"incoming_call\"}" }, { ...good, box: "b".repeat(3401) },
    { ...good, token: "ngan" }, { ...good, data: { event: "incoming_call" } }];
  for (const body of bad) assert.equal((await post(body)).status, 400, JSON.stringify(body));
  assert.equal((await post(good, { "Content-Type": "text/plain" })).status, 400);
  assert.equal((await post("x".repeat(9000))).status, 413);
  assert.equal(calls.length, 0);
});

test("chặn theo IP và theo token; không đưa token thô vào khóa hạn mức", async () => {
  const keys = [];
  for (const name of ["IP_LIMIT", "TOKEN_LIMIT"]) {
    const saved = env[name];
    env[name] = { limit: async ({ key }) => (keys.push(key), { success: false }) };
    assert.equal((await post(good)).status, 429);
    env[name] = saved;
  }
  assert.ok(!keys.includes(good.token));
  assert.equal(calls.length, 0);
});

test("ánh xạ lỗi FCM", async () => {
  const error = (status, errorCode) => () => Response.json({ error: { details: [{ errorCode }] } }, { status });
  for (const [answer, expected] of [
    [error(404, "UNREGISTERED"), 410], [error(404, "KHAC"), 502], [error(400, "INVALID_ARGUMENT"), 400],
    [error(429, "QUOTA_EXCEEDED"), 429], [error(503, "UNAVAILABLE"), 502],
    [() => new Response("<html>", { status: 500 }), 502],
    [() => { throw new Error("mạng"); }, 502]]) {
    fcm = answer;
    assert.equal((await post(good)).status, expected);
  }
});

test("401 làm lấy lại quyền ở lần sau", async () => {
  fcm = () => new Response("{}", { status: 401 });
  await post(good);
  fcm = () => Response.json({});
  assert.equal((await post(good)).status, 200);
  assert.equal(calls.filter(({ url }) => url.includes("oauth2")).length, 2);
});

test("thiếu hoặc hỏng khóa thì 503, không lộ chi tiết", async () => {
  for (const value of [undefined, "{", "{}"]) {
    env.FIREBASE_SERVICE_ACCOUNT = value;
    const response = await post(good);
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: { code: "not_ready" } });
  }
});

test("health, đường lạ và sai phương thức", async () => {
  const get = (path) => worker.fetch(new Request(`https://r.example${path}`), env);
  assert.equal((await get("/health")).status, 200);
  assert.equal((await get("/")).status, 404);
  assert.equal((await get("/v1/push")).status, 405);
});
