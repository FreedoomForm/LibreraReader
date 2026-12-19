import { encryptPoolToLbr1, jsonResponse, loadActivePool } from "./_shared.js";

export const config = { runtime: "edge" };

export default async function handler(request) {
  if (request.method === "OPTIONS") return jsonResponse({ ok: true });
  const pool = await loadActivePool(false);
  const envelope = await encryptPoolToLbr1(pool);
  return new Response(JSON.stringify({ tag_name: "librera-ai-config", body: envelope }), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "Access-Control-Allow-Origin": "*"
    }
  });
}
