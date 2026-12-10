// GET/HEAD /<key>/<bucket>/<object path>, with Range support, for testing the downloads.
// Anything without the right key is a plain 404, so nothing here can be browsed or guessed at.
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const [, key, bucketName, ...rest] = url.pathname.split("/");
    if (!env.KEY || key !== env.KEY) return new Response("Not found", { status: 404 });
    if (request.method !== "GET" && request.method !== "HEAD") return new Response("Method not allowed", { status: 405 });
    const bucket = { app: env.APP, base: env.BASE, ms: env.MS }[bucketName];
    const name = decodeURIComponent(rest.join("/"));
    if (!bucket || !name) return new Response("Not found", { status: 404 });

    // a pack never changes under its name; the manifest does
    const cache = name.startsWith("manifest/") ? "public, max-age=300" : "public, max-age=31536000, immutable";

    if (request.method === "HEAD") {
      const head = await bucket.head(name);
      if (!head) return new Response("Not found", { status: 404 });
      const headers = new Headers();
      head.writeHttpMetadata(headers);
      headers.set("etag", head.httpEtag);
      headers.set("accept-ranges", "bytes");
      headers.set("content-length", String(head.size));
      headers.set("cache-control", cache);
      return new Response(null, { headers });
    }

    let object;
    try {
      object = await bucket.get(name, { range: request.headers });
    } catch (e) {
      return new Response("Range not satisfiable", { status: 416 });
    }
    if (!object) return new Response("Not found", { status: 404 });

    const headers = new Headers();
    object.writeHttpMetadata(headers);
    headers.set("etag", object.httpEtag);
    headers.set("accept-ranges", "bytes");
    headers.set("cache-control", cache);
    if (object.range && request.headers.has("range")) {
      const { offset = 0, length = object.size - offset } = object.range;
      headers.set("content-range", `bytes ${offset}-${offset + length - 1}/${object.size}`);
      headers.set("content-length", String(length));
      return new Response(object.body, { status: 206, headers });
    }
    headers.set("content-length", String(object.size));
    return new Response(object.body, { headers });
  },
};
