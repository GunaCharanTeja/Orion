import test from "node:test";
import assert from "node:assert/strict";
import worker, { isReport, MAX_BYTES } from "./worker.js";

// a zip whose first entry is named report.json: just the local header is enough for the check
function zip(name = "report.json", extra = 40) {
  const header = new Uint8Array(30 + name.length + extra);
  header.set([0x50, 0x4b, 0x03, 0x04]);
  header[26] = name.length;
  header.set(new TextEncoder().encode(name), 30);
  return header;
}

const env = (limit = true) => {
  const kept = [];
  return {
    kept,
    REPORTS: { put: async (key, body, options) => kept.push({ key, size: body.byteLength, options }) },
    LIMITER: { limit: async () => ({ success: limit }) },
  };
};

const post = (body, headers = {}) =>
  new Request("https://reports.example/v1/report", {
    method: "POST",
    body,
    headers: { "content-type": "application/zip", "content-length": String(body.byteLength), ...headers },
  });

test("a report is kept under the day, with a random name and the type", async () => {
  const e = env();
  const response = await worker.fetch(post(zip()), e);
  assert.equal(response.status, 204);
  assert.equal(e.kept.length, 1);
  assert.match(e.kept[0].key, /^reports\/\d{4}-\d\d-\d\d\/[0-9a-f-]{36}\.zip$/);
  assert.equal(e.kept[0].options.httpMetadata.contentType, "application/zip");
});

test("nothing about the sender is in the key or the stored metadata", async () => {
  const e = env();
  await worker.fetch(post(zip(), { "cf-connecting-ip": "203.0.113.9", "user-agent": "Orion" }), e);
  assert.doesNotMatch(JSON.stringify(e.kept), /203\.0\.113|Orion/);
});

test("other paths and methods, types and sizes are turned away", async () => {
  const e = env();
  assert.equal((await worker.fetch(new Request("https://reports.example/"), e)).status, 404);
  assert.equal((await worker.fetch(new Request("https://reports.example/v1/report"), e)).status, 405);
  assert.equal((await worker.fetch(post(zip(), { "content-type": "text/plain" }), e)).status, 415);
  const big = new Uint8Array(MAX_BYTES + 1);
  assert.equal((await worker.fetch(post(big), e)).status, 413);
  assert.equal((await worker.fetch(post(new Uint8Array(100)), e)).status, 400);
  assert.equal((await worker.fetch(post(zip("other.txt")), e)).status, 400);
  assert.equal(e.kept.length, 0);
});

test("too many from one address get 429 and keep nothing", async () => {
  const e = env(false);
  const response = await worker.fetch(post(zip()), e);
  assert.equal(response.status, 429);
  assert.equal(response.headers.get("retry-after"), "60");
  assert.equal(e.kept.length, 0);
});

test("only a zip that starts with report.json is a report", () => {
  assert.equal(isReport(zip()), true);
  assert.equal(isReport(zip("stack.txt")), false);
  assert.equal(isReport(new Uint8Array(10)), false);
});
