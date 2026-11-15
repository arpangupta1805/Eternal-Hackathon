// Prints what each phone reported: status, peers, counters and its recent mesh event log.
//   npm run phone-logs                 all phones, last 40 lines each
//   npm run phone-logs -- --lines 200  more lines
//   npm run phone-logs -- --node a1b2c3d4
const args = process.argv.slice(2);
const opt = (name, dflt) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 ? args[i + 1] : dflt;
};
const server = opt('server', 'http://localhost:8080');
const n = Number(opt('lines', 40));
const only = opt('node', null);

const res = await fetch(`${server}/admin/api/debug`);
const { server_time: serverTime, phones } = await res.json();
if (phones.length === 0) console.log('No phone has reported yet. Phones report every 15 s while online.');
const t = (ms) => new Date(ms).toLocaleTimeString('en-GB');
for (const p of phones) {
  if (only && p.node_id !== only) continue;
  const ago = Math.round((serverTime - p.last_seen) / 1000);
  console.log(`\n=== ${p.node_id} ${p.role}  ${p.model} (Android SDK ${p.android_sdk})  last report ${ago}s ago, battery ${p.battery ?? '?'}%`);
  console.log(`    status:  ${p.status}`);
  console.log(`    peers:   ${p.peers.length ? p.peers.join(', ') : 'none'}`);
  console.log(`    packets: ${p.packets}   ${Object.entries(p.stats).map(([k, v]) => `${k} ${v}`).join(', ')}`);
  for (const l of p.lines.slice(-n)) console.log(`    ${t(l.at)}  ${l.text}`);
}
