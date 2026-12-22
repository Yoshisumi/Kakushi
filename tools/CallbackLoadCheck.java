package app.yoshisumi.kakushi.test;

// Run in a disposable host JVM without the app classes. The native library
// must refuse to load before starting any core threads without its callbacks.
final class CallbackLoadCheck {
    public static void main(String[] args) {
        try {
            System.load(args[0]);
        } catch (UnsatisfiedLinkError e) {
            if (e.getMessage().contains("unsupported JNI version")) return;
            throw e;
        }
        throw new AssertionError("JNI accepted a missing callback interface");
    }
}
