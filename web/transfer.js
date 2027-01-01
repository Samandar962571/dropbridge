import {CHUNK_SIZE} from './crypto.js';
// Small, bounded batches amortize asynchronous file reads and AES-GCM work.
export const DIRECT_BATCH = 16;
// Read and encrypt only a small bounded batch. Promise.all preserves input
// order even if reads finish in a different order. The caller sends serially.
export async function prepareDirectBatch(file, seq, capacity, encrypt) {
  const total = Math.ceil(file.size / CHUNK_SIZE);
  const count = Math.min(DIRECT_BATCH, total-seq, capacity);
  if (!Number.isSafeInteger(seq) || seq < 0 || !Number.isSafeInteger(count) || count < 1)
    throw Error('Invalid transfer batch');
  return Promise.all(Array.from({length: count}, async (_, i) => {
    const n = seq+i, offset = n*CHUNK_SIZE;
    return encrypt(n, new Uint8Array(await file.slice(offset, offset+CHUNK_SIZE).arrayBuffer()));
  }));
}

// Auto-send may not silently widen the target list. The selected snapshot
// must consist entirely of explicitly selected, authenticated current peers.
export function eligibleAutoTargets(selected, explicit, current, allowSole=false) {
  const sole=allowSole&&selected.length===1&&[...current.values()].filter(p=>p.key).length===1;
  return selected.length && selected.every(p=>p?.key&&current.get(p.id)===p&&(sole||explicit.has(p.id))) ? selected.slice() : [];
}

// Only a native client connected to the app's own private LAN server may
// prefer its encrypted local relay. Never route through the public server
// for this optimization, and retain direct for files over the relay limit.
export function preferNativeLanRelay(nativeClient, lanMode, size, limit) {
  return nativeClient === true && lanMode === true && Number.isSafeInteger(size) &&
    size >= 0 && Number.isSafeInteger(limit) && limit > 0 && size <= limit;
}
