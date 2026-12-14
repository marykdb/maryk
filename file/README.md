# Maryk File

Small expect/actual file IO layer used by tooling and stores to read/write local files in a cross‑platform way.

## Supported operations
- `File.size(path: String): Long?` – returns the file size when available.
- `File.readText(path: String): String?` – reads file content or `null` if it does not exist.
- `File.readText(path, maxBytes)` and `File.readBytes(path, maxBytes)` – bounded reads; return `null` when content exceeds the byte limit.
- `File.readBytes(path: String): ByteArray?` – reads binary content.
- `File.readChunks(path, chunkSize, onChunk): Boolean` – reads a regular file in bounded chunks, defaulting to 64 KiB; returns `false` when unavailable.
- `File.writeText(path: String, contents: String)` – writes text, creating parent directories when possible.
- `File.writeBytes(path: String, contents: ByteArray)` – writes binary content.
- `File.appendText(path: String, contents: String)` – appends text, creating the file when absent.
- `File.moveReplace(sourcePath, destinationPath)` – moves a file into place, replacing its destination.
- `File.syncFile(path)` and `File.syncParentDirectory(path)` – flush file contents/metadata and the containing directory entry; return `false` when the platform cannot do so.
- `File.delete(path: String): Boolean` – deletes the file, returning `true` on success.
- `resolveFilePath(directory, relativePath)` joins local paths using the host platform’s separators.
- `verifyManagedExportFile(path, bytes)` checks the selected file against its
  revision's SHA-256 manifest. It returns the revision id or `null` for a standalone file.

`File.readText` decodes UTF-8 strictly. Malformed bytes fail the read instead of
silently changing stored metadata or import text through replacement characters.
Text writes and appends validate the entire string before opening the file, so
an unpaired surrogate leaves existing contents intact.

## Platforms
Actual implementations exist for:
- JVM (Android callers can use the JVM artifact; no dedicated Android target)
- POSIX native (Linux, macOS, iOS, tvOS, watchOS and Android Native)
- mingwX64

These are file primitives, not a datastore transaction. Callers own publication
and recovery for multi-file output and must check synchronization results when
durability is required.

For a set of related files, `publishManagedRevision` stages a revision and
its manifest before replacing `.maryk-export/current`. Read that pointer
once per export and open every file from the same revision directory.
Managed publication uses a native rename for the pointer. On the JVM it
fails if the filesystem rejects atomic replacement. The general-purpose
`File.moveReplace` still allows a regular move. If the rename or the final
directory sync has an uncertain outcome, read `current` before retrying.
Keep the prior complete revision until readers have finished with it.

Read a managed file once and pass the same bytes to verification and parsing.
For example, to read a UTF-8 file from a specific revision, use

```kotlin
val bytes = requireNotNull(File.readBytes(path, maxBytes = 64 * 1024 * 1024))
val revision = requireNotNull(verifyManagedExportFile(path, bytes))
val text = bytes.decodeToString(throwOnInvalidSequence = true)
```

Verification reads the manifest in chunks with a 64 MiB limit. It throws if
the selected entry is missing, duplicated or mismatched. It does not check the
contents of other files or authenticate the publisher. A file copied outside
the revision directory has no manifest association.

## Usage
```kotlin
val path = "example.txt"
File.writeText(path, "hello")
val content = File.readText(path) // "hello"
File.appendText(path, " world")
File.delete(path)
```
