// Orion crash-report intake (Cloudflare Worker + R2).
//
// The app sends one small zip with POST /v1/report, and only from the phones of players who agreed to it. This
// keeps the zip in a private R2 bucket and says nothing back. It stores no address and no header of the sender:
// the object's name is a random id under the day, and nothing else about the request is kept.

export const MAX_BYTES = 1_000_000;

const answer = (status, headers = {}) => new Response(null, { status, headers });

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname !== "/v1/report") return answer(404);
    if (request.method !== "POST") return answer(405, { Allow: "POST" });
    if ((request.headers.get("content-type") || "").split(";")[0].trim() !== "application/zip") return answer(415);

    const length = Number(request.headers.get("content-length") || 0);
    if (!length) return answer(411);
    if (length > MAX_BYTES) return answer(413);

    // a few a minute from one address is a player; more is not. The key is used for the count and is not kept.
    if (env.LIMITER) {
      const { success } = await env.LIMITER.limit({ key: request.headers.get("cf-connecting-ip") || "none" });
      if (!success) return answer(429, { "Retry-After": "60" });
    }

    const body = await request.arrayBuffer();
    if (body.byteLength === 0 || body.byteLength > MAX_BYTES) return answer(413);
    if (!isReport(new Uint8Array(body))) return answer(400);

    const day = new Date().toISOString().slice(0, 10);
    await env.REPORTS.put(`reports/${day}/${crypto.randomUUID()}.zip`, body, {
      httpMetadata: { contentType: "application/zip" },
    });
    return answer(204);
  },
};

// A zip (local header "PK\3\4") whose first entry is the summary, as the app writes it.
export function isReport(bytes) {
  if (bytes.length < 40 || bytes[0] !== 0x50 || bytes[1] !== 0x4b || bytes[2] !== 0x03 || bytes[3] !== 0x04) return false;
  const nameLength = bytes[26] | (bytes[27] << 8);
  const name = new TextDecoder().decode(bytes.subarray(30, 30 + nameLength));
  return name === "report.json";
}
