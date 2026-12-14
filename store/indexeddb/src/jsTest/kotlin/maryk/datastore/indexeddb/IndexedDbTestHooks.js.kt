package maryk.datastore.indexeddb

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.js

internal actual fun supportsDistinctNaNPayloadsForTests(): Boolean = false

internal actual suspend fun installIndexedDbForTests() {
    installFakeIndexedDb()
}

internal actual fun deleteTestDatabase(databaseName: String, onSuccess: () -> Unit, onError: (String) -> Unit) {
    js(
        """
        const request = globalThis.indexedDB.deleteDatabase(databaseName);
        request.onsuccess = () => onSuccess();
        request.onerror = () => onError((request.error && request.error.message) || "IndexedDB deletion failed");
        request.onblocked = () => {
            request.onsuccess = request.onerror = request.onblocked = null;
            onError("IndexedDB deletion blocked after closing the test store");
        };
        """
    )
}

internal actual suspend fun upgradeNativeIndexedDbForTests(databaseName: String) = suspendCancellableCoroutine<Unit> { continuation ->
    upgradeNativeIndexedDbForTests(
        databaseName = databaseName,
        onSuccess = { continuation.resume(Unit) },
        onError = { continuation.resumeWithException(IllegalStateException(it)) },
    )
}

private fun upgradeNativeIndexedDbForTests(
    databaseName: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
) {
    js(
        """
        const request = globalThis.indexedDB.open(databaseName, 2);
        request.onupgradeneeded = () => {
            if (!request.result.objectStoreNames.contains("versionchange-test")) {
                request.result.createObjectStore("versionchange-test");
            }
        };
        request.onsuccess = () => { request.result.close(); onSuccess(); };
        request.onerror = () => onError((request.error && request.error.message) || "IndexedDB upgrade failed");
        """
    )
}

internal actual suspend fun <T> withoutWebLocksPlatform(block: suspend () -> T): T {
    val snapshot = captureAndDisableWebLocks()
    return try {
        block()
    } finally {
        restoreWebLocks(snapshot)
    }
}

internal actual suspend fun <T> withThrowingWebLocksPlatform(block: suspend () -> T): T {
    val snapshot = captureAndInstallThrowingWebLocks()
    return try {
        block()
    } finally {
        restoreWebLocks(snapshot)
    }
}

internal actual fun webLocksAvailableForTests(): Boolean = js(
    "typeof navigator !== 'undefined' && !!navigator.locks && typeof navigator.locks.request === 'function'"
)

internal actual suspend fun <T> withFixedWallClockForTests(
    epochMillis: Double,
    block: suspend () -> T,
): T {
    val originalNow = replaceDateNow(epochMillis)
    return try {
        block()
    } finally {
        restoreDateNow(originalNow)
    }
}

internal actual suspend fun <T> withoutBroadcastChannelForTests(block: suspend () -> T): T {
    val snapshot = captureAndDisableBroadcastChannel()
    return try {
        block()
    } finally {
        restoreBroadcastChannel(snapshot)
    }
}

internal actual fun setLeaseAcquisitionHandoffHookForTests(hook: (() -> Unit)?) {
    indexedDbLeaseAcquisitionHandoffHook = hook
}

internal actual fun setOpenResumeHookForTests(hook: (() -> Unit)?) {
    indexedDbOpenResumeHook = hook
}

internal actual fun installCursorContinueHookForTests(hook: () -> Unit): () -> Int = js(
    """
    (function() {
        const prototype = globalThis.IDBCursor.prototype;
        const original = prototype.continue;
        let calls = 0;
        prototype.continue = function(...arguments_) {
            const result = original.apply(this, arguments_);
            calls++;
            hook();
            return result;
        };
        return function() {
            prototype.continue = original;
            return calls;
        };
    })()
    """
)

internal actual fun installReceiptQueueFailureForTests(databaseName: String, message: String): (() -> Boolean)? = js(
    """
    (function() {
        if (typeof IDBObjectStore === "undefined") return null;
        const prototype = IDBObjectStore.prototype;
        const original = prototype.put;
        let failed = false;
        prototype.put = function(value, key) {
            if (!failed && this.name === "meta" && this.transaction.db.name === databaseName &&
                key && new TextDecoder().decode(Uint8Array.from(key)).startsWith("maryk.transaction/")) {
                failed = true;
                throw new DOMException(message, "QuotaExceededError");
            }
            return original.apply(this, arguments);
        };
        return function() { prototype.put = original; return failed; };
    })()
    """
)

internal actual fun installBroadcastPostFailureForTests(databaseName: String): (() -> Int)? = js(
    """
    (function() {
        if (typeof BroadcastChannel !== "function") return null;
        const prototype = BroadcastChannel.prototype;
        const original = prototype.postMessage;
        let failed = 0;
        prototype.postMessage = function(message) {
            const kind = this.name === "maryk-indexeddb-lease:" + databaseName ? 1 :
                this.name === "maryk-indexeddb-updates:" + databaseName ? 2 : 0;
            if (kind) {
                failed |= kind;
                throw new DOMException("Injected BroadcastChannel post failure", "InvalidStateError");
            }
            return original.call(this, message);
        };
        return function() { prototype.postMessage = original; return failed; };
    })()
    """
)

private fun captureAndDisableWebLocks(): dynamic = js(
    """
    (function() {
        const hasNavigator = typeof navigator !== "undefined";
        const hadOwnLocks = hasNavigator && Object.prototype.hasOwnProperty.call(navigator, "locks");
        const ownLocksDescriptor = hadOwnLocks
            ? Object.getOwnPropertyDescriptor(navigator, "locks")
            : undefined;
        if (hasNavigator) {
            Object.defineProperty(navigator, "locks", { configurable: true, value: undefined });
        }
        return { hasNavigator, hadOwnLocks, ownLocksDescriptor };
    })()
    """
)

private fun replaceDateNow(epochMillis: Double): dynamic = js(
    "(function() { const original = Date.now; Date.now = () => epochMillis; return original; })()"
)

private fun captureAndDisableBroadcastChannel(): dynamic = js(
    "(function() { const value = globalThis.BroadcastChannel; globalThis.BroadcastChannel = undefined; return value; })()"
)

private fun restoreBroadcastChannel(snapshot: dynamic) {
    js("globalThis.BroadcastChannel = snapshot")
}

private fun restoreDateNow(originalNow: dynamic) {
    js("Date.now = originalNow")
}

private fun restoreWebLocks(snapshot: dynamic) {
    js(
        """
        if (snapshot.hasNavigator) {
            if (snapshot.hadOwnLocks) {
                Object.defineProperty(navigator, "locks", snapshot.ownLocksDescriptor);
            } else {
                delete navigator.locks;
            }
        }
        """
    )
}

private fun captureAndInstallThrowingWebLocks(): dynamic = js(
    """
    (function() {
        const hasNavigator = typeof navigator !== "undefined";
        const hadOwnLocks = hasNavigator && Object.prototype.hasOwnProperty.call(navigator, "locks");
        const ownLocksDescriptor = hadOwnLocks
            ? Object.getOwnPropertyDescriptor(navigator, "locks")
            : undefined;
        if (hasNavigator) {
            Object.defineProperty(navigator, "locks", {
                configurable: true,
                get() {
                    throw new Error("Web Locks getter failed");
                }
            });
        }
        return { hasNavigator, hadOwnLocks, ownLocksDescriptor };
    })()
    """
)
