package xyz.doikki.videoplayer.adfilter;

/** Minimal TS PCR reader for the first few kilobytes of a segment. */
final class TsPcr {

    private static final int MIN_PACKETS = 8;
    private static final int PACKET_SIZE = 188;
    private static final long MAX_PCR_BASE = 1L << 33;

    private TsPcr() {
    }

    static boolean looksLikeTransportStream(byte[] buffer, int length) {
        int packets = length / PACKET_SIZE;
        if (packets < MIN_PACKETS) return false;
        if ((buffer[0] & 0xff) != 0x47) return false;
        int aligned = 1;
        for (int i = 1; i < packets; i++) if ((buffer[i * PACKET_SIZE] & 0xff) == 0x47) aligned++;
        return aligned * 2 >= packets;
    }

    /** First PCR in 90kHz ticks, or -1 when absent. */
    static long firstPcr(byte[] buffer, int length) {
        if (!looksLikeTransportStream(buffer, length)) return PcrProbe.UNKNOWN;
        int index = 0;
        while (index <= length - PACKET_SIZE) {
            if ((buffer[index] & 0xff) != 0x47) { index++; continue; }
            int afc = (buffer[index + 3] >>> 4) & 0x03;
            if ((afc & 0x02) != 0) {
                int fieldLength = buffer[index + 4] & 0xff;
                if (fieldLength >= 7 && (buffer[index + 5] & 0x10) != 0) {
                    double b6 = buffer[index + 6] & 0xff;
                    double b7 = buffer[index + 7] & 0xff;
                    double b8 = buffer[index + 8] & 0xff;
                    double b9 = buffer[index + 9] & 0xff;
                    double b10 = buffer[index + 10] & 0xff;
                    double value = b6 * 33554432 + b7 * 131072 + b8 * 512 + b9 * 2 + b10 / 128;
                    if (value >= 0 && value < MAX_PCR_BASE) return (long) value;
                }
            }
            index += PACKET_SIZE;
        }
        return PcrProbe.UNKNOWN;
    }
}
