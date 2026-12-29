import {CHUNK_SIZE} from './crypto.js';
export const DIRECT_BATCH = 4;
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
