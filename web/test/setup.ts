// A real IndexedDB in Node, so the convergence suite drives the ACTUAL store rather than a
// stand-in for it. Testing a merge against a Map would assert that the merge function is
// self-consistent; testing it against a real object store also asserts that the transaction
// boundaries, the compound index and the key coercion are right — which is where the failures
// actually live.
import "fake-indexeddb/auto";
