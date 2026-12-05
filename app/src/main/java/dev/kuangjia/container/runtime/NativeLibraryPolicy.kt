package dev.kuangjia.container.runtime

/**
 * The single size rule for extracting a guest native library.
 *
 * A fixed 256 MiB ceiling used to live inline in [GuestRuntime.extractNativeLibraries]. Real
 * engines exceed it: `lib/arm64-v8a/libil2cpp.so` in com.hypergryph.endfield 1.6.4 is
 * 549_013_048 bytes, so every launch of that APK failed at PACKAGE_SETUP with
 * "Native library too large" before a single byte was written. The ceiling below is only a
 * plausibility guard against a corrupt or hostile ZIP; the real constraint is free space on the
 * guest data volume, which the caller checks against the actual byte count.
 */
object NativeLibraryPolicy {
    /** Plausibility ceiling for one extracted library. Not a compatibility or feature limit. */
    const val MAX_LIBRARY_BYTES: Long = 2L * 1024 * 1024 * 1024

    /**
     * @param declared the ZIP entry's uncompressed size, or -1 when the archive does not record
     * it. A negative value is accepted here because the caller enforces the same bound on the
     * bytes it actually streams, so an unrecorded size is never trusted.
     */
    fun acceptsDeclaredSize(name: String, declared: Long): Boolean =
        declared == -1L || declared in 0..MAX_LIBRARY_BYTES

    /** Applied to the running count while copying, so an unrecorded or lying size cannot pass. */
    fun acceptsStreamedBytes(name: String, written: Long): Boolean = written in 0..MAX_LIBRARY_BYTES
}
