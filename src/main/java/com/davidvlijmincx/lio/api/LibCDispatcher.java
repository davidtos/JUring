package com.davidvlijmincx.lio.api;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Dispatcher for native C standard library and Linux system calls using direct MethodHandles.
 */
final class LibCDispatcher {

    // eventfd(2) flags
    static final int EFD_CLOEXEC = 0x80000;
    static final int EFD_NONBLOCK = 0x800;

    // mmap(2) constants (Linux x86-64 / aarch64)
    static final int PROT_READ = 0x1;
    static final int PROT_WRITE = 0x2;
    static final int MAP_SHARED = 0x01;
    static final int MAP_POPULATE = 0x8000;
    static final long MAP_FAILED = -1L;

    static final StructLayout CAPTURE_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO_HANDLE = CAPTURE_STATE_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    /** Size of the message buffer handed to {@code strerror_r(3)}; larger than any libc message. */
    private static final int STRERROR_BUFFER_BYTES = 256;

    private static final Linker linker = Linker.nativeLinker();

    static final MethodHandle MH_FREE_LONG;
    static final MethodHandle MH_FREE_SEGMENT;
    static final MethodHandle MH_OPEN;
    static final MethodHandle MH_CLOSE;
    static final MethodHandle MH_MALLOC;
    static final MethodHandle MH_MALLOC_ADDRESS;
    /**
     * {@code strerror_r(3)}, the thread-safe replacement for {@code strerror(3)}. {@code null}
     * when this libc exposes neither of the two entry points; {@link #strerror(int)} then falls
     * back to a plain {@code "errno N"} message. See the static initializer for the two ABIs.
     */
    static final MethodHandle MH_STRERROR_R;
    static final MethodHandle MH_CALLOC;
    static final MethodHandle MH_MMAP;
    static final MethodHandle MH_MUNMAP;
    static final MethodHandle MH_IO_URING_SETUP;
    static final MethodHandle MH_IO_URING_ENTER;
    static final MethodHandle MH_IO_URING_REGISTER;
    static final MethodHandle MH_EVENTFD;
    static final MethodHandle MH_WRITE;
    static final MethodHandle MH_FCNTL;
    static final MethodHandle MH_SCHED_SETAFFINITY;
    static final MethodHandle MH_SCHED_GETCPU;
    /**
     * {@code posix_fadvise(2)}. The glibc wrapper returns the error number
     * <b>directly</b> ({@code 0} on success, a positive {@code errno} on failure), so this
     * downcall deliberately has no {@code captureCallState("errno")} option.
     */
    static final MethodHandle MH_POSIX_FADVISE;

    /** Linux {@code RLIMIT_MEMLOCK} resource id for {@code getrlimit(2)}. */
    static final int RLIMIT_MEMLOCK = 8;
    /** Linux {@code ENOMEM}. */
    static final int ENOMEM = 12;
    static final MethodHandle MH_GETRLIMIT;

    static {
        SymbolLookup lookup = linker.defaultLookup();

        MH_FREE_LONG = linker.downcallHandle(
                lookup.findOrThrow("free"),
                FunctionDescriptor.ofVoid(JAVA_LONG)
        );

        MH_FREE_SEGMENT = linker.downcallHandle(
                lookup.findOrThrow("free"),
                FunctionDescriptor.ofVoid(ADDRESS)
        );

        MH_OPEN = linker.downcallHandle(
                lookup.findOrThrow("open"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
                // open(2) is variadic: its third argument (mode) is only read for O_CREAT and
                // O_TMPFILE, but the FFM Linker contract still requires it to be declared as
                // the first variadic argument.
                Linker.Option.captureCallState("errno"),
                Linker.Option.firstVariadicArg(2)
        );

        MH_CLOSE = linker.downcallHandle(
                lookup.findOrThrow("close"),
                FunctionDescriptor.ofVoid(JAVA_INT)
        );

        MH_MALLOC = linker.downcallHandle(
                lookup.findOrThrow("malloc"),
                FunctionDescriptor.of(ADDRESS, JAVA_LONG)
        );

        MH_MALLOC_ADDRESS = linker.downcallHandle(
                lookup.findOrThrow("malloc"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG)
        );

        // strerror_r(3) is the thread-safe replacement for strerror(3), but it exists in two ABI
        // flavours that differ only in the return type:
        //  - XSI/POSIX: int strerror_r(int, char *, size_t); fills the caller's buffer
        //    (glibc exports this as __xpg_strerror_r; it is the only strerror_r on musl).
        //  - GNU:       char *strerror_r(int, char *, size_t); may return a pointer to some
        //    static string instead of filling the buffer.
        // Resolve the XSI entry point first and fall back to the POSIX name. The handle is
        // invoked below as returning JAVA_INT, which is safe for both ABIs because the return
        // value is ignored (reading the low return-register bits is valid for either return
        // type); the message is read only from our own bounded, NUL-terminated buffer, so a
        // GNU-style pointer return can never be dereferenced.
        MH_STRERROR_R = lookup.find("__xpg_strerror_r")
                .or(() -> lookup.find("strerror_r"))
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG)))
                .orElse(null);

        MH_CALLOC = linker.downcallHandle(
                lookup.findOrThrow("calloc"),
                FunctionDescriptor.of(ADDRESS, JAVA_LONG, JAVA_LONG)
        );

        MH_MMAP = linker.downcallHandle(
                lookup.findOrThrow("mmap"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG),
                Linker.Option.captureCallState("errno")
        );

        MH_MUNMAP = linker.downcallHandle(
                lookup.findOrThrow("munmap"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG)
        );

        MethodHandle setupSyscall = lookup.find("syscall")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS),
                        Linker.Option.captureCallState("errno"),
                        Linker.Option.firstVariadicArg(1)))
                .orElseThrow();
        MH_IO_URING_SETUP = MethodHandles.insertArguments(setupSyscall, 1, 425L);

        MethodHandle enterSyscall = lookup.find("syscall")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_LONG),
                        Linker.Option.captureCallState("errno"),
                        Linker.Option.firstVariadicArg(1)))
                .orElseThrow();
        MH_IO_URING_ENTER = MethodHandles.insertArguments(enterSyscall, 1, 426L);

        MethodHandle registerSyscall = lookup.find("syscall")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_LONG),
                        Linker.Option.captureCallState("errno"),
                        Linker.Option.firstVariadicArg(1)))
                .orElseThrow();
        MH_IO_URING_REGISTER = MethodHandles.insertArguments(registerSyscall, 1, 427L);

        MH_EVENTFD = linker.downcallHandle(
                lookup.findOrThrow("eventfd"),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT)
        );

        MH_WRITE = linker.downcallHandle(
                lookup.findOrThrow("write"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_LONG)
        );

        MH_FCNTL = linker.downcallHandle(
                lookup.findOrThrow("fcntl"),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT),
                Linker.Option.firstVariadicArg(2)
        );

        // Best-effort CPU affinity for shard threads. Not a critical downcall: it is a syscall
        // and may be descheduled, which the critical-call contract does not allow.
        MH_SCHED_SETAFFINITY = linker.downcallHandle(
                lookup.findOrThrow("sched_setaffinity"),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, ADDRESS)
        );

        // Optional libc symbols: sched_getcpu(3) (affinity telemetry) and posix_fadvise(2)
        // (advisory cache hint) are not available on every libc (e.g. some musl builds). They
        // are resolved lazily/optionally so class initialization cannot fail on a platform that
        // simply does not offer them; the feature throws only when actually used.
        MH_SCHED_GETCPU = lookup.find("sched_getcpu")
                .map(sym -> linker.downcallHandle(sym, FunctionDescriptor.of(JAVA_INT)))
                .orElse(null);

        // Advisory page-cache hint; returns errno directly (no -1/errno convention, no
        // captureCallState) and needs no arena (all arguments are scalars).
        MH_POSIX_FADVISE = lookup.find("posix_fadvise")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT)))
                .orElse(null);

        MH_GETRLIMIT = lookup.find("getrlimit")
                .map(sym -> linker.downcallHandle(sym,
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS)))
                .orElse(null);
    }

    /**
     * Returns the process's {@code RLIMIT_MEMLOCK} as {@code {soft, hard}} in bytes, or
     * {@code null} when {@code getrlimit(2)} is unavailable. {@link Long#MAX_VALUE} represents
     * {@code RLIM_INFINITY}.
     */
    static long[] memlockLimit() {
        MethodHandle handle = MH_GETRLIMIT;
        if (handle == null) {
            return null;
        }
        try (Arena arena = Arena.ofConfined()) {
            // struct rlimit { rlim_t rlim_cur; rlim_t rlim_max; } on 64-bit Linux.
            MemorySegment rlimit = arena.allocate(2L * Long.BYTES, Long.BYTES);
            int rc = (int) handle.invokeExact(RLIMIT_MEMLOCK, rlimit);
            if (rc != 0) {
                return null;
            }
            return new long[]{unlimited(rlimit.get(JAVA_LONG, 0L)),
                    unlimited(rlimit.get(JAVA_LONG, Long.BYTES))};
        } catch (Throwable e) {
            return null;
        }
    }

    private static long unlimited(long value) {
        return value < 0L ? Long.MAX_VALUE : value;
    }

    /**
     * Reports whether this process runs on a platform JUring can drive: Linux on x86-64 or
     * aarch64 (the two architectures whose io_uring syscall numbers and mmap constants are
     * assumed by this implementation). Checked before any native call so a non-Linux JVM gets a
     * clear {@link UnsupportedOperationException} instead of a link error.
     */
    static boolean isSupportedPlatform() {
        return PlatformSupport.isSupportedPlatform();
    }

    static String platformDescription() {
        return PlatformSupport.description();
    }

    private static final LibCDispatcher INSTANCE = new LibCDispatcher();

    static LibCDispatcher create() {
        return INSTANCE;
    }

    private LibCDispatcher() {
    }

    static int errno(MemorySegment callState) {
        return (int) ERRNO_HANDLE.get(callState, 0L);
    }

    static void setErrno(MemorySegment callState, int err) {
        ERRNO_HANDLE.set(callState, 0L, err);
    }

    static final Charset PATH_CHARSET;
    static {
        String enc = System.getProperty("sun.jnu.encoding");
        Charset cs;
        try {
            cs = (enc != null) ? Charset.forName(enc) : StandardCharsets.UTF_8;
        } catch (Exception e) {
            cs = StandardCharsets.UTF_8;
        }
        PATH_CHARSET = cs;
    }

    static byte[] encodePath(String path) {
        if (path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Path contains embedded NUL character: " + path);
        }
        return path.getBytes(PATH_CHARSET);
    }

    int fcntl(int fd, int cmd) {
        try {
            return (int) MH_FCNTL.invokeExact(fd, cmd);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    void free(long address) {
        try {
            MH_FREE_LONG.invokeExact(address);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    void free(MemorySegment address) {
        try {
            MH_FREE_SEGMENT.invokeExact(address);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int open(String path, int flags, int mode) {
        byte[] pathBytes = encodePath(path);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment callState = arena.allocate(CAPTURE_STATE_LAYOUT);
            MemorySegment cPath = arena.allocate(pathBytes.length + 1);
            MemorySegment.copy(pathBytes, 0, cPath, JAVA_BYTE, 0, pathBytes.length);
            cPath.set(JAVA_BYTE, pathBytes.length, (byte) 0);
            int fd = (int) MH_OPEN.invokeExact(callState, cPath, flags | 0x80000 /* O_CLOEXEC */, mode);
            if (fd < 0) {
                return -errno(callState);
            }
            return fd;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    void close(int fd) {
        try {
            MH_CLOSE.invokeExact(fd);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Allocates {@code size} bytes with {@code malloc(3)}. The caller owns the memory and must
     * release it with {@link #free(long)}. A zero-byte request is rounded up to one byte so the
     * result is always a usable, non-NULL segment: some call sites pass zero-length buffers and
     * still hand the returned address to the kernel, where a zero byte count makes the access
     * harmless.
     *
     * @throws OutOfMemoryError when {@code malloc(3)} returns {@code NULL}
     */
    MemorySegment malloc(long size) {
        long requested = Math.max(1L, size);
        MemorySegment segment;
        try {
            segment = (MemorySegment) MH_MALLOC.invokeExact(requested);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
        if (segment.address() == 0L) {
            throw new OutOfMemoryError("malloc(" + requested + ") returned NULL");
        }
        return segment.reinterpret(requested);
    }

    /**
     * Address-only variant of {@link #malloc(long)}; see there for the null/size handling.
     *
     * @throws OutOfMemoryError when {@code malloc(3)} returns {@code NULL}
     */
    long mallocAddress(long size) {
        long requested = Math.max(1L, size);
        long address;
        try {
            address = (long) MH_MALLOC_ADDRESS.invokeExact(requested);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
        if (address == 0L) {
            throw new OutOfMemoryError("malloc(" + requested + ") returned NULL");
        }
        return address;
    }

    /**
     * Returns the libc description of {@code errno}, or {@code "errno N"} when no thread-safe
     * description is available. Uses {@code strerror_r(3)} into a bounded, NUL-terminated buffer
     * and never dereferences a pointer returned by the C function.
     */
    String strerror(int errno) {
        int err = errno < 0 ? -errno : errno;
        MethodHandle strerrorR = MH_STRERROR_R;
        if (strerrorR == null) {
            // libc exposes neither strerror_r entry point; the errno itself is still useful.
            return "errno " + err;
        }
        try (Arena arena = Arena.ofConfined()) {
            // One spare byte beyond the length passed to strerror_r: a truncated XSI message
            // need not be NUL-terminated, and this byte keeps getString() inside the segment.
            MemorySegment buffer = arena.allocate(STRERROR_BUFFER_BYTES + 1L);
            buffer.set(JAVA_BYTE, STRERROR_BUFFER_BYTES, (byte) 0);
            try {
                int rc = (int) strerrorR.invokeExact(err, buffer, (long) STRERROR_BUFFER_BYTES);
                // rc is intentionally not used: it is 0/errno for the XSI ABI and a pointer for
                // the GNU ABI. The buffer is authoritative; see the static initializer.
                String message = buffer.getString(0L);
                return message.isEmpty() ? "errno " + err : message;
            } catch (Throwable e) {
                // A diagnostic helper must never mask the error that is being reported.
                return "errno " + err;
            }
        }
    }

    /**
     * Allocates {@code size} zero-filled bytes with {@code calloc(3)}; see
     * {@link #malloc(long)} for the zero-byte and allocation-failure handling.
     *
     * @throws OutOfMemoryError when {@code calloc(3)} returns {@code NULL}
     */
    MemorySegment calloc(long size) {
        long requested = Math.max(1L, size);
        MemorySegment segment;
        try {
            segment = (MemorySegment) MH_CALLOC.invokeExact(1L, requested);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
        if (segment.address() == 0L) {
            throw new OutOfMemoryError("calloc(1, " + requested + ") returned NULL");
        }
        return segment.reinterpret(requested);
    }

    long mmap(long length, int prot, int flags, int fd, long offset) {
        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment callState = callArena.allocate(CAPTURE_STATE_LAYOUT);
            long address = (long) MH_MMAP.invokeExact(callState, 0L, length, prot, flags, fd, offset);
            if (address == MAP_FAILED) {
                return -errno(callState);
            }
            return address;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int munmap(long address, long length) {
        try {
            return (int) MH_MUNMAP.invokeExact(address, length);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int ioUringSetup(MemorySegment callState, int entries, MemorySegment params) {
        try {
            long res = (long) MH_IO_URING_SETUP.invokeExact(callState, (long) entries, params);
            if (res < 0) {
                return -errno(callState);
            }
            return (int) res;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int ioUringSetup(int entries, MemorySegment params) {
        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment callState = callArena.allocate(CAPTURE_STATE_LAYOUT);
            return ioUringSetup(callState, entries, params);
        }
    }

    int ioUringEnter(MemorySegment callState, int fd, int toSubmit, int minComplete, int flags, MemorySegment arg, long argSize) {
        try {
            long res = (long) MH_IO_URING_ENTER.invokeExact(callState, (long) fd, (long) toSubmit, (long) minComplete, (long) flags, arg, argSize);
            if (res < 0) {
                return -errno(callState);
            }
            return (int) res;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int ioUringEnter(int fd, int toSubmit, int minComplete, int flags, MemorySegment arg, long argSize) {
        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment callState = callArena.allocate(CAPTURE_STATE_LAYOUT);
            return ioUringEnter(callState, fd, toSubmit, minComplete, flags, arg, argSize);
        }
    }

    int ioUringRegister(MemorySegment callState, int fd, int opcode, MemorySegment arg, int nrArgs) {
        try {
            long res = (long) MH_IO_URING_REGISTER.invokeExact(callState, (long) fd, (long) opcode, arg, (long) nrArgs);
            if (res < 0) {
                return -errno(callState);
            }
            return (int) res;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int ioUringRegister(int fd, int opcode, MemorySegment arg, int nrArgs) {
        try (Arena callArena = Arena.ofConfined()) {
            MemorySegment callState = callArena.allocate(CAPTURE_STATE_LAYOUT);
            return ioUringRegister(callState, fd, opcode, arg, nrArgs);
        }
    }

    /**
     * {@code posix_fadvise(fd, offset, length, advice)}.
     *
     * <p>Returns the libc result <b>as-is</b>: {@code 0} on success, the positive
     * {@code errno} on failure (glibc's {@code posix_fadvise} returns errno directly; it is
     * not the {@code -1 + errno} convention). {@code length == 0} means "to the end of the
     * file" (POSIX). This is an advisory call: it does not read or write file data and is
     * not a ring request.
     */
    int posixFadvise(int fd, long offset, long length, int advice) {
        MethodHandle fadvise = MH_POSIX_FADVISE;
        if (fadvise == null) {
            // libc does not expose posix_fadvise; report ENOSYS like a kernel without it.
            return 38;
        }
        try {
            return (int) fadvise.invokeExact(fd, offset, length, advice);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    int eventfd(int initval, int flags) {
        try {
            return (int) MH_EVENTFD.invokeExact(initval, flags);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    long write(int fd, long buf, long count) {
        try {
            return (long) MH_WRITE.invokeExact(fd, buf, count);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * {@code sched_setaffinity(2)}. Returns the raw libc return code ({@code 0} on success,
     * {@code -1} on failure); affinity is best effort and a failure is never fatal.
     */
    int schedSetAffinity(int pid, long cpusetsize, MemorySegment mask) {
        try {
            return (int) MH_SCHED_SETAFFINITY.invokeExact(pid, cpusetsize, mask);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /** {@code sched_getcpu(3)}: the CPU the calling thread is running on, {@code -1} on failure. */
    /** {@code sched_getcpu(3)}: the CPU the calling thread is running on, {@code -1} on failure. */
    int schedGetCpu() {
        MethodHandle getcpu = MH_SCHED_GETCPU;
        if (getcpu == null) {
            // Optional libc symbol (some musl builds omit it); affinity telemetry is best effort.
            return -1;
        }
        try {
            return (int) getcpu.invokeExact();
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    IovecStructure allocateIovec(Arena arena, long bufferSize, long nrIovecs) {
        MemorySegment iovecArray = Iovec.allocateArray(nrIovecs, arena);
        MemorySegment[] buffers = new MemorySegment[(int) nrIovecs];
        boolean sectorAligned = bufferSize >= 512 && (bufferSize & 511L) == 0;
        long alignment = (bufferSize >= 4096 && (bufferSize & 4095L) == 0) ? 4096L
                : sectorAligned ? 512L : 64L;
        MemorySegment slab = arena.allocate(Math.multiplyExact(bufferSize, nrIovecs), alignment);

        for (int i = 0; i < nrIovecs; i++) {
            MemorySegment nthIovec = Iovec.asSlice(iovecArray, i);
            MemorySegment buffer = slab.asSlice((long) i * bufferSize, bufferSize);

            Iovec.iov_base(nthIovec, buffer);
            Iovec.iov_len(nthIovec, bufferSize);
            buffers[i] = buffer;
        }

        return new IovecStructure(iovecArray, buffers);
    }

    record IovecStructure(MemorySegment iovecArray, MemorySegment[] buffers) {
    }

    MemorySegment alloc(long size) {
        if (size >= 4000) {
            return calloc(size);
        }
        return malloc(size);
    }
}
