package moe.shizuku.manager.adb;

public final class PairingContext {
    private long nativePtr;
    private byte[] message;

    private PairingContext(long nativePtr) {
        this.nativePtr = nativePtr;
        this.message = nativeMsg(nativePtr);
    }

    public static PairingContext create(boolean isClient, byte[] password) {
        if (password == null) return null;
        long pointer = nativeConstructor(isClient, password);
        if (pointer == 0L) return null;
        PairingContext context = new PairingContext(pointer);
        if (context.message == null || context.message.length == 0) {
            context.destroy();
            return null;
        }
        return context;
    }

    public synchronized byte[] msg() {
        if (nativePtr == 0L || message == null) return null;
        return message.clone();
    }

    public synchronized boolean initCipher(byte[] theirMessage) {
        if (nativePtr == 0L || theirMessage == null) return false;
        return nativeInitCipher(nativePtr, theirMessage);
    }

    public synchronized byte[] encrypt(byte[] input) {
        if (nativePtr == 0L || input == null) return null;
        return nativeEncrypt(nativePtr, input);
    }

    public synchronized byte[] decrypt(byte[] input) {
        if (nativePtr == 0L || input == null) return null;
        return nativeDecrypt(nativePtr, input);
    }

    public synchronized void destroy() {
        if (nativePtr == 0L) return;
        long pointer = nativePtr;
        nativePtr = 0L;
        message = null;
        nativeDestroy(pointer);
    }

    private static native long nativeConstructor(boolean isClient, byte[] password);

    private native byte[] nativeMsg(long pointer);

    private native boolean nativeInitCipher(long pointer, byte[] theirMessage);

    private native byte[] nativeEncrypt(long pointer, byte[] input);

    private native byte[] nativeDecrypt(long pointer, byte[] input);

    private native void nativeDestroy(long pointer);
}
