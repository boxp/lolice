import { checkOutgoing, exchange, listenChannel, roleLink } from './langfuse-channel.mjs';
import { receiveOnce } from './langfuse-manager.mjs';
import { decodeEvents } from './langfuse-events.mjs';
import { maxArchive, maxSealed as limit } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const sealed = bytes => bytes.length > 68 && bytes.length <= limit &&
  bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01'));

// An empty request can only read the object whose creation was acknowledged.
// Take each operation before awaiting the downstream response.
export function relayHandler(forward) {
  let read;
  const write = receiveOnce(async bytes => {
    const reply = await forward(bytes);
    if (!reply.equals(Buffer.of(1))) throw Error('missing acknowledgement');
    read = async () => {
      const data = await forward(Buffer.alloc(0));
      if (!sealed(data)) throw Error('invalid sealed response');
      return data;
    };
  });
  return async bytes => {
    if (sealed(bytes)) return write(bytes);
    if (bytes.length || !read) throw Error('invalid transfer');
    const fetch = read;
    read = undefined;
    return fetch();
  };
}

export function listenTransfer({ ips, peer, timeoutMs }) {
  const limits = { maxRequest: limit, maxResponse: limit, timeoutMs };
  const link = roleLink('transfer', 'store', ips);
  const downstream = { ...peer('store'), ...limits, link };
  checkOutgoing(downstream);
  return listenChannel({ ...peer('manager'), ...limits, link: roleLink('manager','transfer',ips) },
    relayHandler(bytes => exchange(downstream, link.port, bytes)));
}

export function listenRestore({ ips, peer, timeoutMs, restore }) {
  return listenChannel({ ...peer('manager'), link: roleLink('manager','restore',ips),
    maxRequest: maxArchive, maxResponse: 1, timeoutMs }, receiveOnce(async bytes => {
    decodeEvents(bytes);
    await restore(bytes);
  }));
}
