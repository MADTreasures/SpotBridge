/*
 * Only needed by the test harness (native/examples/host.rs) when it is built as a program
 * for a device: the Rust runtime of a program calls signal(), which the C library of
 * Android 4.x provides under the name bsd_signal() only. The app's library never uses it.
 */
typedef void (*handler_fn)(int);

extern handler_fn bsd_signal(int signum, handler_fn handler);

__attribute__((visibility("hidden"))) handler_fn signal(int signum, handler_fn handler) {
    return bsd_signal(signum, handler);
}
