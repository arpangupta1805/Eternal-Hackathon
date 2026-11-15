import fs from 'node:fs';
import path from 'node:path';

const MAX_LINES_PER_PHONE = 500;
const MAX_LINES_PER_REPORT = 300;

/**
 * Phone diagnostics. Not part of the order protocol: phones that are online send their mesh event log
 * here every few seconds, so problems on real phones can be read on the laptop
 * (`npm run phone-logs`, or GET /admin/api/debug). Kept in memory and appended to data/phone-logs.jsonl.
 */
export function createDiagnostics({ dataDir = null, now = () => Date.now() } = {}) {
  const phones = new Map(); // node_id -> { info, lines }
  const file = dataDir ? path.join(dataDir, 'phone-logs.jsonl') : null;

  function record(report) {
    const nodeId = String(report.node_id ?? '').slice(0, 16);
    if (!/^[0-9a-f]{8}$/.test(nodeId)) return false;
    const lines = (Array.isArray(report.lines) ? report.lines : [])
      .slice(-MAX_LINES_PER_REPORT)
      .filter((l) => l && Number.isFinite(l.at) && typeof l.text === 'string')
      .map((l) => ({ at: l.at, text: l.text.slice(0, 300) }));
    const info = {
      node_id: nodeId,
      device_id: typeof report.device_id === 'string' ? report.device_id.slice(0, 32) : null,
      role: String(report.role ?? '').slice(0, 16),
      battery: Number.isFinite(report.battery) ? report.battery : null,
      status: String(report.status ?? '').slice(0, 300),
      peers: Array.isArray(report.peers) ? report.peers.slice(0, 20).map((p) => String(p).slice(0, 40)) : [],
      packets: Number.isFinite(report.packets) ? report.packets : null,
      stats: report.stats && typeof report.stats === 'object' ? report.stats : {},
      model: String(report.model ?? '').slice(0, 60),
      android_sdk: Number.isFinite(report.android_sdk) ? report.android_sdk : null,
      last_seen: now(),
    };
    const entry = phones.get(nodeId) ?? { info, lines: [] };
    entry.info = info;
    entry.lines = entry.lines.concat(lines).slice(-MAX_LINES_PER_PHONE);
    phones.set(nodeId, entry);
    if (file) {
      try {
        fs.appendFileSync(file, JSON.stringify({ ...info, lines }) + '\n');
      } catch {
        // Diagnostics must never break the server.
      }
    }
    return true;
  }

  function snapshot() {
    return [...phones.values()]
      .sort((a, b) => b.info.last_seen - a.info.last_seen)
      .map((p) => ({ ...p.info, lines: p.lines }));
  }

  return { record, snapshot };
}
