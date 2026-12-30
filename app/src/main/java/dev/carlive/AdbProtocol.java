package dev.carlive;

final class AdbProtocol {
    static final int A_SYNC = 0x434e5953;
    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;
    static final int A_STLS = 0x534c5453;

    static final int A_VERSION = 0x01000000;
    static final int A_MAXDATA = 4096;
    static final int A_STLS_VERSION = 0x01000000;

    static final int ADB_AUTH_TOKEN = 1;
    static final int ADB_AUTH_SIGNATURE = 2;
    static final int ADB_AUTH_RSAPUBLICKEY = 3;

    private AdbProtocol() { }
}
