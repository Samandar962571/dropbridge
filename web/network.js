// Classify the route actually selected by ICE, rather than guessing from the
// room URL, a device's browser, or the list of candidates gathered.
const result = (kind, label, rttMs = null) => ({kind, label, rttMs});
const unknown = () => result('unknown', 'Direct route unverified');
const waiting = () => result('connecting', 'Connecting');

function ipv4Local(value) {
  const fields = value.split('.');
  if (fields.length !== 4 || !fields.every(x => /^\d{1,3}$/.test(x))) return false;
  const [a,b,c,d] = fields.map(Number);
  if ([a,b,c,d].some(x => x > 255)) return false;
  return a === 10 || a === 127 || (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168) || (a === 169 && b === 254);
}

function ipv6Local(value) {
  // IPv4-mapped IPv6 (both dotted and hexadecimal forms).
  if (value.startsWith('::ffff:')) {
    const mapped = value.slice(7);
    if (ipv4Local(mapped)) return true;
    if (/^[0-9a-f]{1,4}:[0-9a-f]{1,4}$/.test(mapped)) {
      const [hi, lo] = mapped.split(':').map(x => parseInt(x, 16));
      return ipv4Local([hi >> 8, hi & 255, lo >> 8, lo & 255].join('.'));
    }
  }
  // Loopback, RFC 4193 unique local and RFC 4291 link local. Do not count
  // unspecified, multicast, public IPv6, or carrier NAT as local proof.
  if (value === '::1' || /^(?:0{1,4}:){7}0{0,3}1$/.test(value)) return true;
  if (!/^[0-9a-f:]+$/.test(value) || !value.includes(':')) return false;
  const first = parseInt(value.split(':')[0], 16);
  return Number.isInteger(first) && ((first & 0xfe00) === 0xfc00 || (first & 0xffc0) === 0xfe80);
}

function localAddress(candidate) {
  // Modern engines use address; some older engines report ip instead.
  const raw = candidate?.address || candidate?.ip;
  if (typeof raw !== 'string' || !raw.trim()) return false;
  const value = raw.trim().toLowerCase().replace(/^\[|\]$/g, '').split('%')[0];
  return /^(?:[a-z0-9-]+\.)+local\.?$/.test(value) || ipv4Local(value) || ipv6Local(value);
}

function statsEntries(report) {
  if (!report) return [];
  // RTCStatsReport is a read-only Map; a values()/forEach() implementation
  // also supports mock reports and older browser engines.
  if (typeof report.values === 'function') return Array.from(report.values());
  if (typeof report.forEach === 'function') {
    const entries = [];
    report.forEach(stat => entries.push(stat));
    return entries;
  }
  return Object.values(report);
}

function selectedPair(entries, lookup) {
  const transports = entries.filter(s => s.type === 'transport' && s.selectedCandidatePairId);
  const active = transports.filter(s => s.dtlsState !== 'closed' && s.dtlsState !== 'failed');
  if (transports.length) {
    if (!active.length) return null;
    const ids = [...new Set(active.map(s => s.selectedCandidatePairId))];
    if (ids.length !== 1) return null; // never guess when two routes disagree
    const pair = lookup.get(ids[0]);
    return pair?.type === 'candidate-pair' && pair.state === 'succeeded' ? pair : null;
  }
  // Firefox/older implementations may omit transport selection metadata.
  const explicit = entries.filter(s => s.type === 'candidate-pair' && s.selected === true && s.state === 'succeeded');
  if (explicit.length) return explicit.length === 1 ? explicit[0] : null;
  const nominated = entries.filter(s => s.type === 'candidate-pair' && s.nominated === true && s.state === 'succeeded');
  return nominated.length === 1 ? nominated[0] : null;
}

export async function classifyPeer(pc, dc) {
  if (!pc || !dc || dc.readyState !== 'open') return waiting();
  if (['closed','failed','disconnected'].includes(pc.connectionState) ||
      ['closed','failed','disconnected'].includes(pc.iceConnectionState)) return waiting();
  if (typeof pc.getStats !== 'function') return unknown();
  try {
    const report = await pc.getStats();
    if (dc.readyState !== 'open' ||
        ['closed','failed','disconnected'].includes(pc.connectionState) ||
        ['closed','failed','disconnected'].includes(pc.iceConnectionState)) return waiting();
    const entries = statsEntries(report).filter(Boolean);
    const lookup = new Map(entries.filter(s => s.id).map(s => [s.id, s]));
    const pair = selectedPair(entries, lookup);
    if (!pair) return unknown();
    const l = lookup.get(pair.localCandidateId);
    const r = lookup.get(pair.remoteCandidateId);
    const rtt = pair.currentRoundTripTime;
    const rttMs = typeof rtt === 'number' && Number.isFinite(rtt) && rtt >= 0 ? Math.round(rtt * 1000) : null;
    const lt = l?.candidateType;
    const rt = r?.candidateType;
    if (lt === 'relay' || rt === 'relay') return result('relay', 'TURN relay', rttMs);
    if (lt === 'host' && rt === 'host') {
      if (localAddress(l) && localAddress(r)) return result('local', 'Local direct', rttMs);
      if (!(l?.address || l?.ip) || !(r?.address || r?.ip)) return result('unknown','Direct route unverified',rttMs);
      // Host-host alone is not evidence of a LAN; host candidates can be
      // globally routable. No exact physical network is inferred even when
      // both endpoints are private or mDNS-obscured.
      return result('direct', 'Online direct', rttMs);
    }
    // A peer-reflexive private endpoint may have been learned from a
    // private-network connectivity check. Do not classify server-reflexive
    // or public candidates as local, even when their relatedAddress is private.
    if ((lt === 'host' && rt === 'prflx' || lt === 'prflx' && rt === 'host' || lt === 'prflx' && rt === 'prflx') &&
        localAddress(l) && localAddress(r)) return result('local','Local direct',rttMs);
    const directTypes = new Set(['host', 'srflx', 'prflx']);
    if (directTypes.has(lt) && directTypes.has(rt)) return result('direct', 'Online direct', rttMs);
    return result('unknown', 'Direct route unverified', rttMs);
  } catch {
    return unknown();
  }
}

export function roomMode(peers = []) {
  const entries = peers instanceof Map ? [...peers.values()] : Array.from(peers);
  const kinds = entries.map(peer => typeof peer === 'string' ? peer : peer?.kind);
  const confirmed = kinds.filter(k => ['local', 'direct', 'relay'].includes(k));
  const unique = new Set(confirmed);
  if (!unique.size) return 'Private room';
  if (unique.size > 1) return 'Mixed mode';
  // If any route is still waiting/unverified, don't label the entire room.
  if (confirmed.length !== kinds.length) return 'Private room';
  if (unique.has('local')) return 'Local mode';
  if (unique.has('direct')) return 'Online direct';
  return 'Online relay';
}
