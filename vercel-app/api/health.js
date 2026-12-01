import { jsonResponse, loadActivePool, routerState } from "./_shared.js";

export const config = { runtime: "edge" };

export default async function handler(request) {
  if (request.method === "OPTIONS") return jsonResponse({ ok: true });
  const pool = await loadActivePool(false);
  const disabled = pool.disabledKeys || [];
  const activeGoogle = (pool.googleKeys || []).filter((k) => !disabled.includes(k)).length;
  const activeZai = (pool.zaiKeys || []).filter((k) => !disabled.includes(k)).length;
  return jsonResponse({
    ok: true,
    service: "librera-smart-ai-router",
    mode: "stateless-rate-limit-router",
    routingStrategy: pool.routingStrategy || "26b_then_31b",
    cfWorkerUrl: pool.cfWorkerUrl || "",
    activeGoogleKeys: activeGoogle,
    activeZaiKeys: activeZai,
    totalGemmaTpmBudget: activeGoogle * 30000,
    stats: routerState.stats,
    updatedAt: pool.updatedAt || ""
  });
}
