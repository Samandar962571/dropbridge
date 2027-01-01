package io.dropbridge.app;

/** Prefer the encrypted on-LAN server only in an explicitly joined LAN room. */
final class LanTransferPolicy {
    private LanTransferPolicy() {}
    static boolean preferRelay(boolean lan, long size, long limit, long receiverLimit) {
        return lan && size >= 0 && limit > 0 && receiverLimit >= 0 && size <= Math.min(limit, receiverLimit);
    }
}
