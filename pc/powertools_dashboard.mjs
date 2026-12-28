#!/usr/bin/env node
/**
 * Bridge adapter that reuses agy-powertools/lib/{analytics,dashboard,pricing}.mjs
 * to emit a compact JSON snapshot for the mobile-adapted Powertools dashboard.
 */
import { homedir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const args = process.argv.slice(2);
function argVal(flag, fallback) {
  const i = args.indexOf(flag);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
}

const preset = argVal('--preset', '7d');
const source = argVal('--source', 'all');

const home = homedir();
const pluginLib = join(home, '.gemini', 'config', 'plugins', 'agy-powertools', 'lib');
const appDataDir = join(home, '.gemini', 'antigravity');

async function main() {
  const analytics = await import(pathToFileURL(join(pluginLib, 'analytics.mjs')).href);
  const dashboard = await import(pathToFileURL(join(pluginLib, 'dashboard.mjs')).href);
  const pricing = await import(pathToFileURL(join(pluginLib, 'pricing.mjs')).href);

  const raw = analytics.usageDashboard(appDataDir);
  const rawRequests = Array.isArray(raw?.requests) ? raw.requests : [];
  const errors = Array.isArray(raw?.errors) ? raw.errors : [];

  // Load real pricing rates from agy-powertools pricing store and price each request
  let rateList = [];
  try {
    const pDir = join(appDataDir, 'plugin_data', 'agy-powertools');
    const store = pricing.createPricingStore(pDir);
    const loaded = store?.get ? store.get() : null;
    if (Array.isArray(loaded?.rates)) rateList = loaded.rates;
  } catch {}

  const requests = rawRequests.map(r => {
    const est = rateList.length && pricing.estimateCost ? pricing.estimateCost(r, rateList) : null;
    const usd = typeof est === 'number' && Number.isFinite(est) ? est : (typeof r.costUsd === 'number' ? r.costUsd : null);
    return usd != null ? { ...r, cost: usd, costUsd: usd } : r;
  });

  // Map preset to dateRange
  const now = Date.now();
  let range;
  if (preset === '24h') {
    range = { start: now - 24 * 3600 * 1000, end: now, label: '过去 24 小时' };
  } else if (preset === '30d') {
    range = { start: now - 30 * 24 * 3600 * 1000, end: now, label: '过去 30 天' };
  } else if (preset === 'all') {
    const minTs = requests.reduce((m, r) => (Number.isFinite(r.timestampMs) && r.timestampMs < m ? r.timestampMs : m), now - 7 * 24 * 3600 * 1000);
    range = { start: minTs, end: now, label: '全部记录' };
  } else {
    range = { start: now - 7 * 24 * 3600 * 1000, end: now, label: '过去 7 天' };
  }

  const sum = dashboard.summarizeRequests(requests, range, [], { source });
  const projSum = typeof dashboard.summarizeProjects === 'function'
    ? dashboard.summarizeProjects(requests, range, { source })
    : [];

  // Build 7-row (or up to 14-day) x 24-hour heatmap from selected requests
  const selected = requests.filter(r =>
    Number.isFinite(r.timestampMs) && r.timestampMs >= range.start && r.timestampMs <= range.end
  );
  const dayMap = new Map();
  for (const r of selected) {
    const dt = new Date(r.timestampMs);
    const dayKey = `${String(dt.getMonth() + 1).padStart(2, '0')}/${String(dt.getDate()).padStart(2, '0')}`;
    const hr = dt.getHours();
    if (!dayMap.has(dayKey)) {
      dayMap.set(dayKey, { day: dayKey, hours: Array.from({ length: 24 }, () => ({ tokens: 0, requests: 0, cost: 0 })) });
    }
    const cell = dayMap.get(dayKey).hours[hr];
    cell.requests += 1;
    cell.tokens += (r.inputTokens || 0) + (r.cacheReadTokens || 0) + (r.outputTokens || 0);
    cell.cost += Number(r.costUsd || r.cost || 0) || 0;
  }
  const heatmap = Array.from(dayMap.values()).slice(-7);

  const totalInputAndCache = (sum.inputTokens || 0) + (sum.cacheReadTokens || 0);
  const cacheHitRate = totalInputAndCache > 0
    ? Math.round(((sum.cacheReadTokens || 0) / totalInputAndCache) * 1000) / 10
    : 0;

  const models = (sum.models || [])
    .filter(m => (m.requests || 0) > 0)
    .sort((a, b) => (b.tokens || 0) - (a.tokens || 0))
    .slice(0, 12)
    .map(m => ({
      id: m.id,
      label: dashboard.modelDisplayName ? dashboard.modelDisplayName(m.id) : m.id,
      requests: m.requests || 0,
      success: m.success || 0,
      errors: m.errors || 0,
      recorded: m.recorded || 0,
      tokens: m.tokens || 0,
      cost: Number(m.cost || 0),
      healthBuckets: Array.from({ length: 32 }, (_, idx) => {
        const b = (m.healthBuckets || [])[idx];
        if (!b) return 0;
        if ((b.errors || 0) > 0) return -1;
        if ((b.good || 0) > 0) return 1;
        if ((b.recorded || 0) > 0) return 2;
        return 0;
      })
    }));

  const projects = (Array.isArray(projSum) ? projSum : (projSum?.projects || []))
    .filter(p => (p.requests || 0) > 0)
    .sort((a, b) => (b.tokens || 0) - (a.tokens || 0))
    .slice(0, 15)
    .map(p => ({
      name: p.label || p.name || p.id || 'Unknown',
      requests: p.requests || 0,
      tokens: p.tokens || 0,
      cost: Number(p.cost || 0)
    }));

  const recentRequests = selected
    .slice()
    .sort((a, b) => (b.timestampMs || 0) - (a.timestampMs || 0))
    .slice(0, 60)
    .map(r => ({
      ts: r.timestampMs || 0,
      model: dashboard.modelDisplayName ? dashboard.modelDisplayName(dashboard.modelIdentity(r.model).id) : String(r.model || ''),
      status: r.status || 'recorded',
      inputTokens: r.inputTokens || 0,
      cacheReadTokens: r.cacheReadTokens || 0,
      outputTokens: r.outputTokens || 0,
      cost: Number(r.costUsd || r.cost || 0) || 0,
      project: r.workspaceName || r.project || ''
    }));

  const recentErrors = errors
    .filter(e => Number.isFinite(e.timestampMs) && e.timestampMs >= range.start && e.timestampMs <= range.end)
    .sort((a, b) => (b.timestampMs || 0) - (a.timestampMs || 0))
    .slice(0, 60)
    .map(e => ({
      ts: e.timestampMs || 0,
      model: String(e.model || ''),
      code: String(e.code || e.statusCode || ''),
      message: String(e.message || e.error || '').slice(0, 220)
    }));

  // Pricing catalog
  const rates = rateList.slice(0, 24).map(r => ({
    model: r.model || r.id || '',
    input: r.input ?? 0,
    cache: r.cache ?? 0,
    output: r.output ?? 0
  }));

  const out = {
    ok: true,
    preset,
    rangeLabel: range.label,
    rangeStart: range.start,
    rangeEnd: range.end,
    updatedAtMs: Date.now(),
    summary: {
      requests: Array.isArray(sum.requests) ? sum.requests.length : (Number(sum.requests) || selected.length),
      success: Number(sum.success || 0),
      errors: Number(sum.errors || 0),
      recorded: Number(sum.recorded || 0),
      retryErrorCount: Number(sum.retryErrorCount || 0),
      tokens: Number(sum.tokens || 0),
      inputTokens: Number(sum.inputTokens || 0),
      cacheReadTokens: Number(sum.cacheReadTokens || 0),
      outputTokens: Number(sum.outputTokens || 0),
      cost: Number(sum.cost || 0),
      priced: Number(sum.priced || 0),
      avgCost: (Number(sum.priced || 0)) > 0 ? Number(sum.cost || 0) / Number(sum.priced) : 0,
      cacheHitRate,
      points: sum.points || []
    },
    heatmap,
    models,
    projects,
    recentRequests,
    recentErrors,
    rates
  };
  process.stdout.write(JSON.stringify(out));
}

main().catch(err => {
  process.stdout.write(JSON.stringify({ ok: false, error: String(err?.message || err) }));
  process.exit(1);
});
