import { readFileSync } from 'node:fs';
import { networkInterfaces } from 'node:os';

// Linux, dedicated synthetic network namespace only. This is a snapshot,
// not a substitute for an enforced ingress/egress deny on a real Pod.
export function assertQuiescent() {
  const interfaces = Object.keys(networkInterfaces());
  if (interfaces.length !== 1 || interfaces[0] !== 'lo') throw Error('unexpected interface');
  assertNoTCP();
}

// The synthetic Pod also has a CNI interface. Its separate Calico policy
// denies both directions. This check only detects lingering TCP state.
export function assertNoTCP() {
  for (const family of ['tcp', 'tcp6']) {
    const [header, ...rows] = readFileSync('/proc/self/net/' + family, 'utf8').trim().split('\n');
    if (header.split(/\s+/)[3] !== 'st' ||
        rows.some(row => row.trim().split(/\s+/)[3] !== '06')) // TCP_TIME_WAIT
      throw Error('network not quiescent');
  }
}
