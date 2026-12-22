// The manager sees only its own key, authenticated peer material and local restic.
import { checkOutgoing, exchange, listenChannel, roleLink } from './langfuse-channel.mjs';
import { manageTransfer, receiveOnce } from './langfuse-manager.mjs';
import { decodeEvents } from './langfuse-events.mjs';
import { maxArchive as archive, maxSealed as sealed } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

export async function listenManager({ ips, peer, timeoutMs, binary, parent, passwordFile }) {
  const outgoing = (role, maxRequest, maxResponse) => {
    const link = roleLink('manager', role, ips);
    const options = { ...peer(role), link, maxRequest, maxResponse, timeoutMs };
    checkOutgoing(options);
    return data => exchange(options, link.port, data);
  };
  const transfer = outgoing('transfer', sealed, sealed);
  const restore = outgoing('restore', archive, 1);
  const link = roleLink('capture', 'manager', ips);
  const result = Promise.withResolvers();
  // The caller may be waiting on the client's socket before observing completion.
  result.promise.catch(() => {});
  const listener = await listenChannel({ ...peer('capture'), link, maxRequest: archive,
    maxResponse: 1, timeoutMs, signalReady: true }, receiveOnce(async input => {
    try {
      decodeEvents(input);
      await manageTransfer(input, { binary, parent, passwordFile, transfer, restore });
      result.resolve();
    } catch (error) {
      result.reject(error);
      throw error;
    }
  }));
  listener.stopped.then(() => result.reject(Error("manager closed before completion")));
  return Object.assign(listener, { completed: result.promise });
}
