/**
 * "Something in the store changed" — the whole of this client's state management.
 *
 * There is no store library here, and that is a decision: the read surface renders from
 * IndexedDB, IndexedDB has no change notification of its own, and what the UI actually needs is
 * one bit — reload your query — after a batch commits or a frame applies. A version counter and
 * a listener set is that bit, in fifteen lines, and it composes with React's own
 * `useSyncExternalStore` without an adapter.
 */

let version = 0;
const listeners = new Set<() => void>();

export function bump(): void {
	version += 1;
	for (const listener of listeners) listener();
}

export function getVersion(): number {
	return version;
}

export function subscribe(listener: () => void): () => void {
	listeners.add(listener);
	return () => {
		listeners.delete(listener);
	};
}
